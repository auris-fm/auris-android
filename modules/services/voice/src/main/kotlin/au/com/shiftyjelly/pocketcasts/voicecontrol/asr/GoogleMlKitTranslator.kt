package au.com.shiftyjelly.pocketcasts.voicecontrol.asr

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Google ML Kit on-device translation (source language -> English).
 *
 * ML Kit downloads a per-language model on first use; [startDownload] triggers that
 * download for a given source language. Translation is synchronous over the
 * ML Kit Task API, bridged to a suspend function.
 *
 * Language codes follow ML Kit's ISO-639-1 set. Cantonese (`yue`) is not a distinct
 * ML Kit language, so it is routed through Mandarin Chinese (`zh`) as a pragmatic
 * fallback (same script, closest supported model) rather than failing.
 */
@Singleton
class GoogleMlKitTranslator @Inject constructor() :
    TranslationStage,
    au.com.shiftyjelly.pocketcasts.voicecontrol.download.TranslationModelAvailability {

    private val translators = ConcurrentHashMap<String, Translator>()

    // Downloads outlive the utterance that started them, so they run off the recognition path's
    // scope. SupervisorJob: one failed language must not cancel the others.
    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Downloaded models, refreshed at startup and whenever a download completes. Read from the
    // recognition path, which must never wait on a model query, so it is answered from here.
    private val downloaded = ConcurrentHashMap.newKeySet<String>()

    @Volatile private var loadedDownloaded = false

    // The in-flight download per language: one entry per language by construction (computeIfAbsent
    // is atomic), so repeated unready utterances join it instead of starting a second download.
    private val downloads = ConcurrentHashMap<String, Job>()

    // The startup load, so a caller that must not get the conservative pre-load answer (the
    // onboarding gate, which reads the model's presence) can wait for it instead of guessing.
    private val initialLoad: Deferred<Unit>

    init {
        // Load the downloaded set at startup so [isReady] answers from real state, not the
        // conservative empty answer, for the first utterance of a session.
        initialLoad = downloadScope.async { loadDownloadedModels() }
    }

    /** Suspends until the startup downloaded-model load has finished. Never queries ML Kit. */
    override suspend fun awaitInitialLoad() {
        initialLoad.join()
    }

    private suspend fun loadDownloadedModels() {
        try {
            val models: Set<TranslateRemoteModel> = awaitTask(
                RemoteModelManager.getInstance().getDownloadedModels(TranslateRemoteModel::class.java),
            )
            downloaded.addAll(models.map { it.language })
        } catch (e: Exception) {
            Timber.w(e, "ML Kit downloaded-model query failed")
        } finally {
            loadedDownloaded = true
        }
    }

    override fun isReady(sourceLanguage: String): Boolean {
        val mlKitLang = mapLanguage(sourceLanguage) ?: return false
        // Before the cache loads, answer "not ready": the utterance is dropped with one ERROR
        // and the download starts, which is the safe direction for a path that cannot wait.
        return loadedDownloaded && mlKitLang in downloaded
    }

    override fun startDownload(sourceLanguage: String): Job {
        val mlKitLang = mapLanguage(sourceLanguage) ?: return Job().apply { complete() }
        if (mlKitLang in downloaded) return Job().apply { complete() }
        // ONE download per language by construction: computeIfAbsent is atomic, and LAZY means the
        // body runs only when this call starts it — a caller that lost the race starts nothing.
        // Deliberately not awaited by recognition: the recognition path must not wait for the
        // download. Onboarding's first-launch job does await it, because there Ready means
        // installed.
        return downloads.computeIfAbsent(mlKitLang) {
            downloadScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                try {
                    awaitTask(translatorFor(mlKitLang).downloadModelIfNeeded())
                    downloaded.add(mlKitLang)
                    Timber.i("ML Kit translation model downloaded for %s", sourceLanguage)
                } catch (e: Exception) {
                    Timber.w(e, "ML Kit translation model download failed for %s", sourceLanguage)
                } finally {
                    downloads.remove(mlKitLang)
                }
            }
        }.also { it.start() }
    }

    override suspend fun translate(text: String, sourceLanguage: String): Result<String> {
        val mlKitLang = mapLanguage(sourceLanguage)
            ?: return Result.failure(IllegalArgumentException("Unsupported ML Kit source language: $sourceLanguage"))
        return try {
            val translator = translatorFor(mlKitLang)
            val translated = awaitTask(translator.translate(text))
            if (translated.isBlank()) {
                Result.failure(IllegalStateException("ML Kit returned blank translation for $sourceLanguage"))
            } else {
                Result.success(translated)
            }
        } catch (e: Exception) {
            Timber.e(e, "ML Kit translation failed for %s (chars=%d)", sourceLanguage, text.length)
            Result.failure(e)
        }
    }

    private fun translatorFor(mlKitLang: String): Translator = translators.getOrPut(mlKitLang) {
        Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(mlKitLang)
                .setTargetLanguage(ML_KIT_ENGLISH)
                .build(),
        )
    }

    /**
     * Maps an ISO-639-1 (or SenseVoice LID) language code to the ML Kit translate
     * language constant. Returns null if there is no ML Kit equivalent.
     */
    internal fun mapLanguage(language: String): String? {
        return when (language.lowercase(Locale.ROOT)) {
            "zh", "yue" -> "zh"

            // Cantonese -> Mandarin Chinese (closest supported model)
            "ja" -> "ja"

            "ko" -> "ko"

            "de" -> "de"

            "es" -> "es"

            "fr" -> "fr"

            "it" -> "it"

            "pt" -> "pt"

            "ru" -> "ru"

            "ar" -> "ar"

            "nl" -> "nl"

            "sv" -> "sv"

            else -> null
        }
    }

    private suspend fun <T> awaitTask(task: com.google.android.gms.tasks.Task<T>): T = suspendCancellableCoroutine { cont ->
        task.addOnSuccessListener { result ->
            if (cont.isActive) cont.resumeWith(Result.success(result))
        }.addOnFailureListener { e ->
            if (cont.isActive) cont.resumeWith(Result.failure(e))
        }
    }

    companion object {
        private const val ML_KIT_ENGLISH = "en"
    }
}
