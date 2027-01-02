package au.com.shiftyjelly.pocketcasts.voicecontrol.asr

import androidx.annotation.VisibleForTesting
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import timber.log.Timber

@Singleton
class SenseVoiceBackend @Inject constructor() : AsrBackend {

    private var recognizer: OfflineRecognizer? = null
    private var modelDir: File? = null
    private var loadedDir: File? = null

    override suspend fun ensureReady(): Result<Unit> = withContext(Dispatchers.IO) {
        val dir = modelDir
        if (dir == null || !dir.exists()) {
            return@withContext Result.failure(IllegalStateException("SenseVoice model directory not set"))
        }
        val modelFile = File(dir, SENSEVOICE_MODEL_FILENAME)
        val tokensFile = File(dir, SENSEVOICE_TOKENS_FILENAME)
        if (!modelFile.exists() || !tokensFile.exists()) {
            return@withContext Result.failure(IllegalStateException("SenseVoice model files missing"))
        }
        // Called on every engine start now, and a start can be frequent (route and
        // gate transitions). Reloading the model each time would be pure cost, so a
        // recogniser already built from this same directory is reused.
        if (recognizer != null && loadedDir == dir) {
            return@withContext Result.success(Unit)
        }
        loadVerified = false
        try {
            val config = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    senseVoice = OfflineSenseVoiceModelConfig(model = modelFile.absolutePath),
                    tokens = tokensFile.absolutePath,
                    numThreads = 4,
                    provider = "cpu",
                ),
            )
            val previous = recognizer
            recognizer = null
            loadedDir = null
            previous?.release()
            val created = OfflineRecognizer(config = config)
            // A stop can land while this load is in flight and release the backend; assigning
            // here would leave a live recogniser on a released backend, retaining the model
            // (hundreds of MB of native memory) for the life of the process with no service
            // left to release it. Release what was built and report.
            if (!currentCoroutineContext().isActive) {
                created.release()
                return@withContext Result.failure(CancellationException("cancelled during model load"))
            }
            recognizer = created
            loadVerified = true
            loadedDir = dir
            Timber.i("SenseVoiceBackend ready")
            Result.success(Unit)
        } catch (e: Exception) {
            recognizer = null
            Timber.e(e, "SenseVoice initialization failed")
            Result.failure(e)
        }
    }

    override suspend fun transcribe(samples: FloatArray, sampleRateHz: Int): AsrResult = withContext(Dispatchers.IO) {
        val rec = recognizer
        if (rec == null) {
            return@withContext AsrResult(text = "", detectedLanguage = null)
        }
        try {
            val stream = rec.createStream()
            try {
                stream.acceptWaveform(samples, sampleRateHz)
                rec.decode(stream)
                val result = rec.getResult(stream)
                val trimmed = result.text.trim()
                if (trimmed.isEmpty()) {
                    AsrResult(text = "", detectedLanguage = null)
                } else {
                    val lang = resolveDetectedLanguage(result.lang, trimmed)
                    val cleanText = stripLanguageTag(trimmed)
                    AsrResult(text = cleanText, detectedLanguage = lang)
                }
            } finally {
                stream.release()
            }
        } catch (e: Exception) {
            Timber.e(e, "SenseVoice transcription failed")
            AsrResult(text = "", detectedLanguage = null)
        }
    }

    /**
     * Sets the model directory path. Called by
     * [au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelManager] after download.
     */
    fun setModelDir(dir: File) {
        modelDir = dir
    }

    private var loadVerified = false

    /**
     * P1 (reviewer be375ea1): load evidence = THIS loader's successful creation from the
     * content-verified bytes of the pinned manifest identity ([SENSEVOICE_MANIFEST_ID]).
     */
    override fun loadedModelRef(): au.com.shiftyjelly.pocketcasts.voicecontrol.upload.model.ModelRef? {
        if (!loadVerified) return null
        return au.com.shiftyjelly.pocketcasts.voicecontrol.upload.model.ModelRef.Named(
            "sense-voice",
            SENSEVOICE_MANIFEST_ID,
        )
    }

    override val requiredModel: ModelSpec = ModelSpec(
        files = listOf(
            ModelFile(
                // sha256 = LFS oid of model.int8.onnx at the pinned commit: an existing cache is
                // re-verified before it can be labeled with the pinned manifest identity.
                url = "$SENSEVOICE_BASE_URL/$SENSEVOICE_MODEL_FILENAME",
                filename = SENSEVOICE_MODEL_FILENAME,
                sha256 = "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51",
                manifestId = SENSEVOICE_MANIFEST_ID,
            ),
            ModelFile(
                // tokens.txt is a raw (non-LFS) file; its digest is pinned from the bytes
                // fetched at the pinned commit, so EVERY manifest artifact is content-verified.
                url = "$SENSEVOICE_BASE_URL/$SENSEVOICE_TOKENS_FILENAME",
                filename = SENSEVOICE_TOKENS_FILENAME,
                sha256 = "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc",
                manifestId = SENSEVOICE_MANIFEST_ID,
            ),
        ),
        targetDir = "sensevoice-model",
    )

    override val capabilities: AsrCapabilities = AsrCapabilities(
        supportedLanguages = setOf("zh", "en", "ja", "ko", "yue"),
        canTranslateToEnglish = false,
        requiresSnapdragon = false,
    )

    override fun release() {
        recognizer?.release()
        recognizer = null
        loadedDir = null
        // P1 (reviewer be375ea1): released load state can NEVER claim the artifact for a
        // later invocation.
        loadVerified = false
    }

    companion object {
        // Hosted on the project's own R2 bucket (download.auris.fm): a byte-identical copy of the
        // pinned upstream revision, wire-hashed by cloud against the LFS sha256 pins below. The
        // pinned revision comment from the mirror switch (reviewer 704ef15a) still applies.
        private const val SENSEVOICE_BASE_URL =
            "https://download.auris.fm/asr/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/2365baeacb507f821a0c8120fcee3d484dba7a07"

        @VisibleForTesting
        internal fun modelBaseUrl() = SENSEVOICE_BASE_URL

        /**
         * Manifest identity source (reviewer 57719ad2): the dated upstream release tag (2024-07-17)
         * PLUS the pinned repo commit — the record names the commit so the artifact set the weights
         * were verified at is unambiguous, not just the mutable repo head.
         */
        private const val SENSEVOICE_MANIFEST_ID =
            "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17@2365baeacb507f821a0c8120fcee3d484dba7a07"
        private const val SENSEVOICE_MODEL_FILENAME = "model.int8.onnx"
        private const val SENSEVOICE_TOKENS_FILENAME = "tokens.txt"

        // SenseVoice emits tags like <|zh|> / <|zh/en|>; structured `result.lang` is the same form.
        private val LANG_TAG = Regex("^<\\|([a-zA-Z0-9]+)(?:/[a-zA-Z0-9]+)?\\|>")
        private val PLAIN_LANG = Regex("^[a-zA-Z]{2,8}$")
        private val SUPPORTED_LANGS = setOf("zh", "en", "ja", "ko", "yue")

        /**
         * Prefer structured LID; fall back to a leading text tag.
         * Always returns a bare code (`zh`, `en`, …) so ML Kit can consume it —
         * never the raw `<|zh|>` token that sherpa puts in `result.lang`.
         */
        internal fun resolveDetectedLanguage(structuredLang: String?, text: String): String? {
            normalizeLanguageCode(structuredLang)?.let { return it }
            return detectLanguage(text)
        }

        /** Maps `<|zh|>` / `<|zh/en|>` / `zh` → `zh`; unrecognized / unsupported → null. */
        internal fun normalizeLanguageCode(raw: String?): String? {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val code = LANG_TAG.matchEntire(trimmed)?.groupValues?.get(1)?.lowercase()
                ?: trimmed.takeIf { PLAIN_LANG.matches(it) }?.lowercase()
                ?: return null
            return code.takeIf { it in SUPPORTED_LANGS }
        }

        private fun detectLanguage(text: String): String? {
            val code = LANG_TAG.find(text)?.groupValues?.get(1)?.lowercase() ?: return null
            return code.takeIf { it in SUPPORTED_LANGS }
        }

        private fun stripLanguageTag(text: String): String {
            return text.replace(LANG_TAG, "").trim()
        }
    }
}
