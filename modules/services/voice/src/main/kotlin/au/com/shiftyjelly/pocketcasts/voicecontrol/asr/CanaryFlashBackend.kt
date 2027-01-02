package au.com.shiftyjelly.pocketcasts.voicecontrol.asr

import androidx.annotation.VisibleForTesting
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineCanaryModelConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * NVIDIA Canary Flash 182m backend for de/es/fr (English capability is the model's own
 * but English routes to SenseVoice for speed).
 *
 * Canary Flash is a distilled multilingual model with native speech translation to
 * English. It runs through sherpa-onnx `OfflineRecognizer` with an `OfflineCanaryModelConfig`
 * that selects source/target languages. For the de/es/fr cohort the default task is
 * **translate** (`srcLang` = the voice language: the chosen language, otherwise the phone's
 * locale; `tgtLang` = "en") so commands arrive as English,
 * matching the monolingual intent-router design.
 */
@Singleton
class CanaryFlashBackend @Inject constructor(
    /** The language voice runs in: the chosen one, or the phone's locale. */
    private val voiceLanguage: VoiceLanguage,
) : AsrBackend {

    private var recognizer: OfflineRecognizer? = null

    /** Source language baked into the currently loaded recognizer config. */
    private var loadedSrcLang: String? = null
    private var modelDir: File? = null
    private var loadedDir: File? = null

    override suspend fun ensureReady(): Result<Unit> = withContext(Dispatchers.IO) {
        val dir = modelDir
        if (dir == null || !dir.exists()) {
            return@withContext Result.failure(IllegalStateException("Canary Flash model directory not set"))
        }
        val encoderFile = File(dir, CANARY_ENCODER_FILENAME)
        val decoderFile = File(dir, CANARY_DECODER_FILENAME)
        val tokensFile = File(dir, CANARY_TOKENS_FILENAME)
        if (!encoderFile.exists() || !decoderFile.exists() || !tokensFile.exists()) {
            return@withContext Result.failure(IllegalStateException("Canary Flash model files missing"))
        }
        val srcLang = canarySourceLanguage()
        // Reject unsupported source languages (e.g. forced via a manual override on a
        // locale Canary does not cover) rather than passing an invalid config to the runtime.
        if (srcLang !in SUPPORTED_SOURCE_LANGUAGES) {
            return@withContext Result.failure(IllegalArgumentException("Unsupported Canary source language: $srcLang"))
        }
        // Prepared on every engine start now, and a start can be frequent (route and gate
        // transitions), so a recogniser already built for this directory and language is reused
        // instead of reloading the model and losing whatever is said while it loads.
        if (recognizer != null && loadedSrcLang == srcLang && loadedDir == dir) {
            return@withContext Result.success(Unit)
        }
        loadVerified = false
        try {
            val config = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    canary = OfflineCanaryModelConfig(
                        encoder = encoderFile.absolutePath,
                        decoder = decoderFile.absolutePath,
                        srcLang = srcLang,
                        tgtLang = "en",
                        usePnc = true,
                    ),
                    tokens = tokensFile.absolutePath,
                    numThreads = 4,
                    provider = "cpu",
                ),
            )
            val previous = recognizer
            recognizer = null
            loadedSrcLang = null
            loadedDir = null
            previous?.release()
            val created = OfflineRecognizer(config = config)
            // A stop can land while this load is in flight and release the backend; assigning
            // here would leave a live recogniser on a released backend, retaining the model for
            // as long as the service runs. Release what was built and report.
            if (!currentCoroutineContext().isActive) {
                created.release()
                return@withContext Result.failure(CancellationException("cancelled during model load"))
            }
            recognizer = created
            loadVerified = true
            loadedSrcLang = srcLang
            loadedDir = dir
            Timber.i("CanaryFlashBackend ready (src=%s, tgt=en)", srcLang)
            Result.success(Unit)
        } catch (e: Exception) {
            recognizer = null
            loadedSrcLang = null
            Timber.e(e, "Canary Flash initialization failed")
            Result.failure(e)
        }
    }

    override suspend fun transcribe(samples: FloatArray, sampleRateHz: Int): AsrResult = withContext(Dispatchers.IO) {
        val rec = recognizer
        val srcLang = loadedSrcLang
        if (rec == null || srcLang == null) {
            return@withContext AsrResult(text = "", detectedLanguage = null)
        }
        try {
            val stream = rec.createStream()
            try {
                stream.acceptWaveform(samples, sampleRateHz)
                rec.decode(stream)
                val result = rec.getResult(stream)
                resultForDecodedText(result.text, srcLang)
            } finally {
                stream.release()
            }
        } catch (e: Exception) {
            Timber.e(e, "Canary Flash transcription failed")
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
     * P1 (reviewer be375ea1): load evidence = THIS loader's successful preparation from the
     * content-verified bytes of the pinned manifest identity ([CANARY_MANIFEST_ID]).
     */
    override fun loadedModelRef(): au.com.shiftyjelly.pocketcasts.voicecontrol.upload.model.ModelRef? {
        if (!loadVerified) return null
        return au.com.shiftyjelly.pocketcasts.voicecontrol.upload.model.ModelRef.Named(
            "canary-flash",
            CANARY_MANIFEST_ID,
        )
    }

    override val requiredModel: ModelSpec = ModelSpec(
        files = listOf(
            // sha256s = LFS oids at the pinned commit; existing caches are re-verified before
            // they can be labeled with the pinned manifest identity.
            ModelFile(
                url = "$CANARY_BASE_URL/$CANARY_ENCODER_FILENAME",
                filename = CANARY_ENCODER_FILENAME,
                sha256 = "7a75b4e2a5857a6dcc0819503bbe3fad66943db4a3ccf21d3f27c633667d303f",
                manifestId = CANARY_MANIFEST_ID,
            ),
            ModelFile(
                url = "$CANARY_BASE_URL/$CANARY_DECODER_FILENAME",
                filename = CANARY_DECODER_FILENAME,
                sha256 = "e41a2ab9c0c2fe81a1e8ade5a45fb02a74bc4db7d1f91b89a54a25e2cf79cba2",
                manifestId = CANARY_MANIFEST_ID,
            ),
            ModelFile(
                url = "$CANARY_BASE_URL/$CANARY_TOKENS_FILENAME",
                filename = CANARY_TOKENS_FILENAME,
                // Raw (non-LFS) file; digest pinned from the bytes fetched at the pinned commit.
                sha256 = "2dae6fc7815f9640645e0c765522b278ee0cef49b482d91f6913e334628d3e77",
                manifestId = CANARY_MANIFEST_ID,
            ),
        ),
        targetDir = CANARY_TARGET_DIR,
    )

    override val capabilities: AsrCapabilities = AsrCapabilities(
        supportedLanguages = setOf("en", "de", "es", "fr"),
        canTranslateToEnglish = true,
        requiresSnapdragon = false,
    )

    override fun release() {
        recognizer?.release()
        recognizer = null
        loadedSrcLang = null
        loadedDir = null
        // P1: released load state can NEVER claim the artifact for a later invocation.
        loadVerified = false
    }

    @VisibleForTesting
    internal fun canarySourceLanguage(): String = voiceLanguage.resolved()

    /** Source language tied to the loaded recognizer (null if not ready). */
    @VisibleForTesting
    internal fun loadedSourceLanguage(): String? = loadedSrcLang

    /**
     * Test seam: bind a loaded source language without constructing native OfflineRecognizer.
     * Mirrors a successful ensureReady() that captured [srcLang].
     */
    @VisibleForTesting
    internal fun bindLoadedSourceLanguageForTest(srcLang: String) {
        loadedSrcLang = srcLang
    }

    companion object {
        // INT8 export of NVIDIA canary-180m-flash (en/de/es/fr), confirmed on HuggingFace:
        // csukuangfj/sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8
        // Hosted on the project's own R2 bucket (download.auris.fm): a byte-identical copy of the
        // exact upstream repo commit the artifacts were verified at
        // (9077164e0d3dd1d5353743e89ceaa1d3a770838c) — the LFS oids below still pin file content.
        private const val CANARY_BASE_URL =
            "https://download.auris.fm/asr/sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8/9077164e0d3dd1d5353743e89ceaa1d3a770838c"

        @VisibleForTesting
        internal fun modelBaseUrl() = CANARY_BASE_URL
        private const val CANARY_ENCODER_FILENAME = "encoder.int8.onnx"
        private const val CANARY_DECODER_FILENAME = "decoder.int8.onnx"
        private const val CANARY_TOKENS_FILENAME = "tokens.txt"
        private const val CANARY_TARGET_DIR = "canary-flash-model"

        /**
         * Manifest identity source (reviewer 57719ad2, 704ef15a): the upstream INT8 export has no
         * version tags, so immutability comes from the PINNED REPO COMMIT (content pinned by the
         * LFS sha256s on the weight files), not from the repo name. The manifest names that commit.
         */
        private const val CANARY_MANIFEST_ID =
            "sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8@9077164e0d3dd1d5353743e89ceaa1d3a770838c"

        private val SUPPORTED_SOURCE_LANGUAGES = setOf("en", "de", "es", "fr")

        /**
         * Maps a Canary decode into the routing ASR result: English text with the
         * loaded recognizer's source language preserved (never relabeled as `en`).
         */
        internal fun asrResultForTranslatedText(
            text: String,
            sourceLanguage: String,
        ): AsrResult = resultForDecodedText(text, sourceLanguage)

        internal fun resultForDecodedText(
            text: String,
            loadedSourceLanguage: String,
        ): AsrResult {
            val trimmed = text.trim()
            return if (trimmed.isEmpty()) {
                AsrResult(text = "", detectedLanguage = loadedSourceLanguage)
            } else {
                AsrResult(text = trimmed, detectedLanguage = loadedSourceLanguage)
            }
        }
    }
}
