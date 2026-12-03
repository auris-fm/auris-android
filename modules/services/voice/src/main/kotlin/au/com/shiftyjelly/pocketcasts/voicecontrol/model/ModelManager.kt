package au.com.shiftyjelly.pocketcasts.voicecontrol.model

import android.content.Context
import android.system.Os
import androidx.annotation.VisibleForTesting
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import timber.log.Timber

internal data class LfmAsset(
    val name: String,
    val url: String,
    val bytes: Long,
    val sha256: String,
)

internal data class LfmRelease(
    val version: String,
    val quant: String?,
    val routerInputFormat: RouterInputFormat,
    val requiredAssets: List<LfmAsset>,
)

internal fun parseLfmManifest(json: String): LfmRelease {
    val manifest = JSONObject(json)
    val version = manifest.getString("version")
    val quant = if (manifest.has("quant") && !manifest.isNull("quant")) {
        manifest.getString("quant").takeIf { it.isNotBlank() }
    } else {
        null
    }
    val formatRaw = if (manifest.has("router_input_format") && !manifest.isNull("router_input_format")) {
        manifest.getString("router_input_format")
    } else {
        null
    }
    val routerInputFormat = RouterInputFormat.parse(formatRaw)
    val assets = manifest.getJSONObject("assets")
    val requiredNames = listOf(
        ModelManager.LFM_MODEL_FILENAME,
        ModelManager.LFM_CLASSIFIER_FILENAME,
        ModelManager.LFM_LABEL_MAP_FILENAME,
    )
    val requiredAssets = requiredNames.map { name ->
        require(assets.has(name)) { "LFM manifest must contain $name" }
        require(name == File(name).name) { "Invalid LFM asset name: $name" }
        val asset = assets.getJSONObject(name)
        LfmAsset(
            name = name,
            url = asset.getString("url"),
            bytes = asset.getLong("bytes"),
            sha256 = asset.getString("sha256"),
        )
    }
    return LfmRelease(
        version = version,
        quant = quant,
        routerInputFormat = routerInputFormat,
        requiredAssets = requiredAssets,
    )
}

internal data class TtsAsset(
    val name: String,
    val url: String,
    val bytes: Long,
    val sha256: String,
)

internal data class TtsRelease(
    val version: String,
    val assets: List<TtsAsset>,
)

/**
 * Every file a Supertonic release must contain; a manifest missing any of
 * them is refused — readiness can never describe a partial install.
 */
internal val TTS_REQUIRED_FILES = setOf(
    "duration_predictor.int8.onnx",
    "text_encoder.int8.onnx",
    "vector_estimator.int8.onnx",
    "vocoder.int8.onnx",
    "tts.json",
    "unicode_indexer.bin",
    "voice.bin",
)

internal fun parseTtsManifest(json: String): TtsRelease {
    val manifest = JSONObject(json)
    val version = manifest.getString("version")
    val assets = manifest.getJSONObject("assets")
    val parsed = assets.keys().asSequence().map { name ->
        require(name == File(name).name) { "Invalid TTS asset name: $name" }
        val asset = assets.getJSONObject(name)
        val bytes = asset.getLong("bytes")
        val sha256 = asset.getString("sha256")
        require(bytes > 0) { "TTS asset $name declares non-positive size" }
        require(sha256.length == 64 && sha256.all { it in '0'..'9' || it in 'a'..'f' }) {
            "TTS asset $name has an invalid sha256"
        }
        TtsAsset(
            name = name,
            url = asset.getString("url"),
            bytes = bytes,
            sha256 = sha256,
        )
    }.toList()
    val missing = TTS_REQUIRED_FILES - parsed.map { it.name }.toSet()
    require(missing.isEmpty()) { "TTS manifest is missing required files: $missing" }
    return TtsRelease(version = version, assets = parsed)
}

@Singleton
open class ModelManager constructor(
    @ApplicationContext private val context: Context,
    /** Discovery manifest URL (spec tts.md §Hosting). A test passes its fixture server's URL. */
    internal val ttsLatestUrl: String = TTS_LATEST_URL,
) {
    private val downloadMutex = Mutex()
    companion object {
        internal const val LFM_MODEL_FILENAME = "model.gguf"
        internal const val LFM_CLASSIFIER_FILENAME = "classifier.bin"
        internal const val LFM_LABEL_MAP_FILENAME = "label_map.json"
        private const val LFM_MANIFEST_FILENAME = "manifest.json"
        private const val LFM_LATEST_URL =
            "https://download.auris.fm/function-call/latest.json"

        internal const val TTS_DIRNAME = "tts-supertonic-3-int8"
        internal const val TTS_MANIFEST_FILENAME = "manifest.json"

        /** The TTS release is discovered through this manifest document (spec tts.md §Hosting). */
        const val TTS_LATEST_URL = "https://download.auris.fm/tts/supertonic-3-int8/latest.json"
    }

    internal val ttsDir: File get() = File(filesDir, TTS_DIRNAME)
    private val ttsManifestFile: File get() = File(ttsDir, TTS_MANIFEST_FILENAME)

    /**
     * Readiness requires the full verified set, not a marker alone: the
     * installed manifest is re-parsed and EVERY asset must be present with
     * its manifest size (sizes were hash-verified at install time). A missing
     * or truncated asset — the model cannot load or repair from that state —
     * reports not-ready, so [ensureLocalVoiceModel] re-downloads and repairs.
     */
    open fun isLocalVoiceModelVerified(): Boolean {
        val manifestFile = ttsManifestFile
        if (!manifestFile.exists()) return false
        val release = try {
            parseTtsManifest(manifestFile.readText())
        } catch (e: Exception) {
            Timber.w(e, "Installed TTS manifest unreadable; model needs repair")
            return false
        }
        return release.assets.all { asset ->
            val f = File(ttsDir, asset.name)
            f.exists() && f.length() == asset.bytes
        }
    }

    /** Kept as the on-disk marker check for tests of the write order. */
    fun isLocalVoiceModelReady(): Boolean = ttsManifestFile.exists()

    /** The verified release's total size in bytes, or null when none is installed. */
    fun localVoiceReleaseBytes(): Long? {
        val manifestFile = ttsManifestFile
        if (!manifestFile.exists()) return null
        return try {
            parseTtsManifest(manifestFile.readText()).assets.sumOf { it.bytes }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Local voice download (spec tts.md §Hosting, "Function-call Release
     * Hosting" shape): discover the release through `latest.json`, download
     * each asset the manifest lists (resumable, retried, size + SHA-256
     * verified by [downloadFile]), atomic per-file renames, manifest written
     * atomically last. Nothing about the release is pinned in the app.
     */
    open suspend fun ensureLocalVoiceModel(): Result<Unit> = withContext(Dispatchers.IO) {
        if (isLocalVoiceModelVerified()) {
            return@withContext Result.success(Unit)
        }
        downloadMutex.withLock {
            if (isLocalVoiceModelVerified()) {
                return@withContext Result.success(Unit)
            }
            val staging = localVoiceStagingDir(0)
            try {
                val manifestResult = downloadLocalVoiceModelInto(staging)
                if (manifestResult.isFailure) return@withContext Result.failure(manifestResult.exceptionOrNull() ?: Exception("download failed"))
                promoteLocalVoiceStaging(staging)
                Result.success(Unit)
            } catch (e: kotlinx.coroutines.CancellationException) {
                // A cancelled caller is never recorded as a download failure.
                throw e
            } catch (e: Exception) {
                // TTS install progress/failure is the CONTROLLER's state, never the
                // recognition pipeline's shared download flow.
                Timber.e(e, "TTS model download failed")
                Result.failure(e)
            }
        }
    }

    /** Staging directory for one install ticket; lives beside the live dir. */
    fun localVoiceStagingDir(ticket: Long): File = File(filesDir, "${TTS_DIRNAME}-staging-$ticket")

    /** Removes every staged download (delete path: nothing reappears). */
    fun discardLocalVoiceStaging() {
        filesDir.listFiles()?.filter { it.name.startsWith("$TTS_DIRNAME-staging-") }?.forEach { it.deleteRecursively() }
    }

    /**
     * Downloads the TTS release INTO [staging] (never the live directory):
     * discover via latest.json, verify each asset (size + SHA-256), report
     * progress. Returns the verified manifest text for promotion.
     */
    open suspend fun downloadLocalVoiceModelInto(staging: File): Result<String> = withContext(Dispatchers.IO) {
        try {
            staging.mkdirs()
            val manifest = downloadText(ttsLatestUrl, "TTS manifest")
            val release = parseTtsManifest(manifest)
            val totalBytes = release.assets.sumOf { it.bytes }
            release.assets.forEachIndexed { index, asset ->
                downloadFile(
                    urlStr = asset.url,
                    dest = File(staging, asset.name),
                    label = "TTS/${asset.name}",
                    expectedSha256 = asset.sha256,
                    expectedBytes = asset.bytes,
                )
                // Real progress for the Settings row: fraction of the
                // release's total bytes after each verified asset.
                val done = release.assets.take(index + 1).sumOf { it.bytes }
                _ttsInstall.value = TtsInstallProgress(
                    percent = if (totalBytes > 0) ((done * 100) / totalBytes).toInt() else 0,
                    totalBytes = totalBytes,
                )
            }
            _ttsInstall.value = TtsInstallProgress(percent = 100, totalBytes = totalBytes)
            // The verified manifest is staged too: promotion writes it into
            // the live directory LAST (its presence marks a complete install).
            File(staging, TTS_MANIFEST_FILENAME).writeText(manifest)
            Result.success(manifest)
        } catch (e: kotlinx.coroutines.CancellationException) {
            // A cancelled caller is never recorded as a download failure.
            staging.deleteRecursively()
            throw e
        } catch (e: Exception) {
            Timber.e(e, "TTS model download into staging failed")
            staging.deleteRecursively()
            Result.failure(e)
        }
    }

    /**
     * Promotes a verified staging directory into the live one: atomic
     * per-file moves, then the manifest written atomically LAST. Called only
     * while the owning ticket is current (the controller's owner thread).
     */
    fun promoteLocalVoiceStaging(staging: File) {
        ttsDir.mkdirs()
        staging.listFiles()?.forEach { file ->
            if (file.name == TTS_MANIFEST_FILENAME) return@forEach
            val dest = File(ttsDir, file.name)
            dest.delete()
            if (!file.renameTo(dest)) {
                file.copyTo(dest, overwrite = true)
                file.delete()
            }
        }
        val manifestText = File(staging, TTS_MANIFEST_FILENAME)
        if (manifestText.exists()) {
            writeAtomically(ttsManifestFile, manifestText.readBytes())
        }
        staging.deleteRecursively()
    }

    @VisibleForTesting
    internal var filesDir: File = context.filesDir

    private val _downloadState = MutableStateFlow<ModelDownloadState>(ModelDownloadState.NotStarted)
    val downloadState: StateFlow<ModelDownloadState> = _downloadState.asStateFlow()

    /** TTS install progress; null when no TTS download is running. */
    data class TtsInstallProgress(val percent: Int, val totalBytes: Long)

    private val _ttsInstall = MutableStateFlow<TtsInstallProgress?>(null)
    val ttsInstall: StateFlow<TtsInstallProgress?> = _ttsInstall.asStateFlow()

    // -- LFM router model --------------------------------------------------

    val lfmDir get() = File(filesDir, "function-call")
    val lfmModelFile get() = File(lfmDir, LFM_MODEL_FILENAME)
    val lfmClassifierFile get() = File(lfmDir, LFM_CLASSIFIER_FILENAME)
    val lfmLabelMapFile get() = File(lfmDir, LFM_LABEL_MAP_FILENAME)
    private val lfmManifestFile get() = File(lfmDir, LFM_MANIFEST_FILENAME)

    fun isLfmModelReady(): Boolean {
        if (!lfmManifestFile.exists()) return false
        return try {
            val release = parseLfmManifest(lfmManifestFile.readText())
            if (!release.routerInputFormat.isReadyForInference) return false
            release.requiredAssets.all { asset ->
                val file = File(lfmDir, asset.name)
                file.isFile && file.length() == asset.bytes
            }
        } catch (e: Exception) {
            Timber.w(e, "LFM manifest is invalid")
            false
        }
    }

    fun lfmReleaseVersion(): String? = lfmRelease()?.version

    internal fun lfmRelease(): LfmRelease? {
        if (!lfmManifestFile.exists()) return null
        return runCatching {
            parseLfmManifest(lfmManifestFile.readText())
        }.getOrNull()
    }

    fun lfmRouterInputFormat(): RouterInputFormat? = lfmRelease()?.routerInputFormat

    suspend fun ensureLfmModel(): Result<Unit> = withContext(Dispatchers.IO) {
        if (isLfmModelReady()) {
            // A fully cached set IS ready, even with nothing downloaded this run: the
            // ASR download before this one must not leave the screen showing its own
            // Downloading(100) forever.
            _downloadState.value = ModelDownloadState.Ready
            return@withContext Result.success(Unit)
        }
        downloadMutex.withLock {
            if (isLfmModelReady()) {
                _downloadState.value = ModelDownloadState.Ready
                return@withContext Result.success(Unit)
            }
            try {
                lfmDir.mkdirs()
                val manifest = downloadText(LFM_LATEST_URL, "LFM manifest")
                val release = parseLfmManifest(manifest)
                if (!release.routerInputFormat.isReadyForInference) {
                    val reason = "Unsupported router_input_format: ${release.routerInputFormat.wireName}"
                    _downloadState.value = ModelDownloadState.Failed(reason = reason)
                    return@withContext Result.failure(IllegalStateException(reason))
                }
                release.requiredAssets.forEach { asset ->
                    downloadFile(
                        urlStr = asset.url,
                        dest = File(lfmDir, asset.name),
                        label = "LFM/${asset.name}",
                        expectedSha256 = asset.sha256,
                        expectedBytes = asset.bytes,
                    )
                }
                writeAtomically(lfmManifestFile, manifest.toByteArray())
                Timber.i(
                    "LFM release %s ready (format=%s)",
                    release.version,
                    release.routerInputFormat.wireName,
                )
                _downloadState.value = ModelDownloadState.Ready
                Result.success(Unit)
            } catch (e: Exception) {
                Timber.e(e, "LFM model download failed")
                _downloadState.value = ModelDownloadState.Failed(reason = e.message ?: e.javaClass.simpleName)
                Result.failure(e)
            }
        }
    }

    // -- Generic ModelSpec download -----------------------------------------

    /**
     * Ready means every file exists AND, where the spec declares a sha256, the CACHED bytes
     * actually hash to it (reviewer 704ef15a): an older cached artifact must not be labeled
     * with the pinned manifest identity. Unverified files force the ensureModel re-download.
     */
    fun isModelReady(spec: au.com.shiftyjelly.pocketcasts.voicecontrol.asr.ModelSpec): Boolean {
        val targetDir = File(filesDir, spec.targetDir)
        return spec.files.all { file -> cachedFileVerified(targetDir, file) }
    }

    /** Digest check off the caller's thread (reviewer ff30b294: hashing a 240MB model must
     *  never run on the main or audio path). */
    suspend fun isModelReadyVerified(spec: au.com.shiftyjelly.pocketcasts.voicecontrol.asr.ModelSpec): Boolean = withContext(Dispatchers.IO) { isModelReady(spec) }

    /**
     * P1 (reviewer a00bb77d, 98ed63b3): the manifest identity this manager verifies for [spec]'s
     * bytes — or null when the cache does not currently match. It adds NO hashing implementation
     * of its own, but it does reuse the single acceptance predicate, so it MAY hash a cached
     * artifact and must never be called on the main/audio thread. Callers pair the identity with
     * the very file that was checked, so no backend has to hash the artifact itself.
     */
    fun verifiedManifestId(spec: au.com.shiftyjelly.pocketcasts.voicecontrol.asr.ModelSpec): String? {
        val targetDir = File(filesDir, spec.targetDir)
        val pinned = spec.files.firstOrNull()?.manifestId?.takeIf { it.isNotEmpty() } ?: return null
        val allVerified = spec.files.all { cachedFileVerified(targetDir, it) }
        return pinned.takeIf { allVerified }
    }

    /** THE one cache-acceptance predicate: exists AND, where a digest is declared, the CACHED
     *  bytes hash to it (reviewer 704ef15a) — an older cached artifact cannot be labeled with
     *  the pinned manifest identity. */
    private fun cachedFileVerified(
        targetDir: File,
        file: au.com.shiftyjelly.pocketcasts.voicecontrol.asr.ModelFile,
    ): Boolean {
        val dest = File(targetDir, file.filename)
        return dest.exists() && (file.sha256.isEmpty() || sha256Matches(dest, file.sha256))
    }

    /**
     * Download all files in [spec] into [spec.targetDir] under [filesDir].
     * Existing files are skipped (no SHA256 re-check unless sha256 is non-empty in the spec).
     */
    suspend fun ensureModel(spec: au.com.shiftyjelly.pocketcasts.voicecontrol.asr.ModelSpec): Result<Unit> = withContext(Dispatchers.IO) {
        if (isModelReady(spec)) {
            // No Ready claim here: the LFM model downloads after this one, so the set is
            // not ready until ensureLfmModel succeeds. State stays with the caller.
            return@withContext Result.success(Unit)
        }
        val targetDir = File(filesDir, spec.targetDir)
        downloadMutex.withLock {
            // Same VERIFIED predicate inside the lock (reviewer 8e0f87c8): a stale cache must
            // never early-return success here — it falls through to downloadFile, which
            // re-verifies/replaces.
            if (spec.files.all { file -> cachedFileVerified(targetDir, file) }) {
                return@withContext Result.success(Unit)
            }
            try {
                targetDir.mkdirs()
                for (file in spec.files) {
                    val dest = File(targetDir, file.filename)
                    downloadFile(file.url, dest, file.filename, file.sha256)
                }
                Result.success(Unit)
            } catch (e: Exception) {
                Timber.e(e, "Model download failed for %s", spec.targetDir)
                _downloadState.value = ModelDownloadState.Failed(reason = e.message ?: e.javaClass.simpleName)
                Result.failure(e)
            }
        }
    }

    private fun downloadFile(
        urlStr: String,
        dest: File,
        label: String,
        expectedSha256: String,
        expectedBytes: Long = -1,
    ) {
        if (dest.exists()) {
            val sizeMatches = expectedBytes < 0 || dest.length() == expectedBytes
            if (sizeMatches && (expectedSha256.isEmpty() || sha256Matches(dest, expectedSha256))) {
                Timber.i("$label model already downloaded (SHA256 verified)")
                return
            }
            Timber.w("$label model file exists but SHA256 mismatch, re-downloading")
        }
        Timber.i("$label model download starting from $urlStr")
        val tmpFile = File(dest.parentFile, "${dest.name}.tmp")
        var maxRetries = 5
        while (maxRetries > 0) {
            try {
                val offset = if (tmpFile.exists()) tmpFile.length() else 0L
                if (offset > 0) Timber.i("$label resuming from byte $offset")
                val connection = URL(urlStr).openConnection() as HttpURLConnection
                connection.connectTimeout = 60000
                connection.readTimeout = 60000
                if (offset > 0) connection.setRequestProperty("Range", "bytes=$offset-")
                val code = connection.responseCode
                if (code != 200 && code != 206) throw Exception("HTTP $code")
                val append = offset > 0 && code == 206
                if (!append && offset > 0) {
                    Timber.w("$label server ignored range request, restarting download")
                }
                val downloadedBeforeRequest = if (append) offset else 0L
                val totalBytes = connection.contentLengthLong + downloadedBeforeRequest
                Timber.i("$label downloading %d bytes total", totalBytes)
                val lastProgressLog = mutableListOf(0)
                connection.inputStream.use { input ->
                    FileOutputStream(tmpFile, append).use { output ->
                        val buffer = ByteArray(65536)
                        var read: Int
                        var downloaded = downloadedBeforeRequest
                        while (input.read(buffer).also { read = it } != -1) {
                            output.write(buffer, 0, read)
                            downloaded += read
                            val pct = if (totalBytes > 0) (downloaded * 100 / totalBytes).toInt() else 0
                            val lastPct = lastProgressLog[0]
                            if (pct - lastPct >= 10) {
                                Timber.i("$label download: %d%% (%d/%d MB)", pct, downloaded / 1_000_000, totalBytes / 1_000_000)
                                lastProgressLog[0] = pct
                            }
                            if (totalBytes > 0) {
                                _downloadState.value = ModelDownloadState.Downloading(
                                    progressPercent = pct,
                                    modelLabel = label,
                                )
                            }
                        }
                    }
                }
                connection.disconnect()
                if (expectedBytes >= 0 && tmpFile.length() != expectedBytes) {
                    throw Exception("$label size mismatch: got ${tmpFile.length()}, expected $expectedBytes")
                }
                if (expectedSha256.isNotEmpty()) verifySha256(tmpFile, expectedSha256, label)
                replaceAtomically(tmpFile, dest)
                Timber.i("$label model download complete")
                maxRetries = 0
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                maxRetries--
                if (maxRetries <= 0) {
                    Timber.e(e, "$label download failed after all retries")
                    throw e
                }
                Timber.w(e, "$label download interrupted, retrying (%d left)", maxRetries)
                Thread.sleep(3000)
            }
        }
    }

    private fun downloadText(urlStr: String, label: String): String {
        var lastError: Exception? = null
        repeat(5) { attempt ->
            try {
                val connection = URL(urlStr).openConnection() as HttpURLConnection
                connection.connectTimeout = 60000
                connection.readTimeout = 60000
                val code = connection.responseCode
                if (code != 200) throw Exception("HTTP $code")
                return connection.inputStream.bufferedReader().use { it.readText() }
            } catch (e: Exception) {
                lastError = e
                if (attempt < 4) {
                    Timber.w(e, "$label download interrupted, retrying (%d left)", 4 - attempt)
                    Thread.sleep(3000)
                }
            }
        }
        throw lastError ?: IllegalStateException("$label download failed")
    }

    private fun writeAtomically(dest: File, bytes: ByteArray) {
        val tmpFile = File(dest.parentFile, "${dest.name}.tmp")
        tmpFile.outputStream().use { it.write(bytes) }
        replaceAtomically(tmpFile, dest)
    }

    private fun replaceAtomically(source: File, dest: File) {
        Os.rename(source.absolutePath, dest.absolutePath)
    }

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            var read: Int
            while (input.read(buffer).also { read = it } != -1) {
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sha256Matches(file: File, expected: String): Boolean {
        return try {
            computeSha256(file) == expected
        } catch (e: Exception) {
            false
        }
    }

    private fun verifySha256(file: File, expected: String, label: String) {
        val actual = computeSha256(file)
        if (actual != expected) {
            file.delete()
            Timber.e("$label model hash mismatch — got $actual, expected $expected")
            throw Exception("$label model corrupt (SHA256 mismatch)")
        }
        Timber.i("$label model hash verified")
    }
}

sealed interface ModelDownloadState {
    data object NotStarted : ModelDownloadState
    data class Downloading(val progressPercent: Int, val modelLabel: String = "") : ModelDownloadState
    data object Ready : ModelDownloadState
    data class Failed(val reason: String) : ModelDownloadState
}
