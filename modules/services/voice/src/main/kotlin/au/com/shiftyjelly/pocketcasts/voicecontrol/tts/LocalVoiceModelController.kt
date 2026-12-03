package au.com.shiftyjelly.pocketcasts.voicecontrol.tts

import android.content.Context
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelManager
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/** Lifecycle state of one local voice model (spec tts.md Testing list). */
sealed interface TtsModelState {
    /** No verified copy on disk. */
    data object Absent : TtsModelState

    /** Download in progress. */
    data class Downloading(val progress: Int) : TtsModelState

    /** Verified on disk, native engine being constructed. */
    data object Loading : TtsModelState

    /** Resident and ready. */
    data object Loaded : TtsModelState

    /** Was resident, released (voice control stopped or memory pressure). */
    data object Released : TtsModelState

    /** Download verification or native construction failed. */
    data class Failed(val reason: String) : TtsModelState
}

/**
 * Owns the resident local voice model: download through the recognition
 * pipeline's downloader, verified load, release, per-model delete.
 *
 * At most one model is resident (spec tts.md §Load, release and cache); the
 * Supertonic model is the only one until the Chinese model slot fills in.
 * Loading runs off the main thread.
 */
open class LocalVoiceModelController(
    private val context: Context,
    private val modelManager: ModelManager,
    private val cache: PhraseCache,
    private val numThreads: Int = 2,
) : LocalModelOwner {

    /** The resident engine, or null when no model is loaded. */
    @Volatile private var residentEngine: SupersessionAwareLocalTts? = null

    /** Which model the resident engine holds (release-version name). */
    @Volatile private var residentModelName: String? = null

    private val mutableState = MutableStateFlow<TtsModelState>(TtsModelState.Absent)
    val state: StateFlow<TtsModelState> = mutableState
    override val currentState: TtsModelState get() = mutableState.value

    /** The engine when the model is loaded, for the routing layer. */
    override fun loadedEngine(): SupersessionAwareLocalTts? = if (mutableState.value is TtsModelState.Loaded) residentEngine else null

    /** Why the last load attempt failed; null when the attempt succeeded or none ran. */
    @Volatile private var lastFailureLogged: String? = null

    /**
     * Loads the Supertonic model if it is not resident: verifies the on-disk
     * copy, downloads through [ModelManager] when missing, then constructs the
     * native engine. Returns the resident engine, or null with the state set
     * to [TtsModelState.Failed]. Concurrent callers coalesce on one load.
     */
    override suspend fun ensureLoaded(): SupersessionAwareLocalTts? = withContext(Dispatchers.IO) {
        loadedEngine()?.let { return@withContext it }
        try {
            residentEngine?.let { return@withContext it }
            mutableState.value = TtsModelState.Loading
            val spec = LocalVoiceModels.supertonicSpec
            val verified = modelManager.isModelReadyVerified(spec)
            if (!verified) {
                mutableState.value = TtsModelState.Downloading(0)
                val result = modelManager.ensureArchiveModel(
                    spec = spec,
                    archiveUrl = LocalVoiceModels.ARCHIVE_URL,
                    archiveSha256 = LocalVoiceModels.ARCHIVE_SHA256,
                    memberPrefix = LocalVoiceModels.ARCHIVE_MEMBER_PREFIX,
                )
                if (result.isFailure) {
                    fail("download failed: ${result.exceptionOrNull()?.message}")
                    return@withContext null
                }
            }
            val dir = File(context.filesDir, spec.targetDir)
            val engine: SupersessionAwareLocalTts = LocalVoiceTtsEngine(
                nativeTts = SherpaOfflineTts(modelDir = dir, numThreads = numThreads),
                audioSink = AudioTrackLocalAudioSink(context),
                phraseCache = cache,
            )
            residentEngine = engine
            residentModelName = LocalVoiceModels.SUPER_TONIC_RELEASE_NAME
            lastFailureLogged = null
            mutableState.value = TtsModelState.Loaded
            engine
        } catch (t: Throwable) {
            fail(t.message ?: t.javaClass.simpleName)
            null
        }
    }

    /** Release the resident model (voice-control stop or memory pressure). */
    override fun release() {
        residentEngine?.let { engine ->
            engine.release()
            cache.evictModel(residentModelName ?: "")
        }
        residentEngine = null
        residentModelName = null
        if (mutableState.value is TtsModelState.Loaded) mutableState.value = TtsModelState.Released
    }

    /**
     * Delete the model (Settings row): releases it if resident, drops its cache
     * entries and removes the verified files, so only its languages return to
     * the system voice.
     */
    override suspend fun delete() = withContext(Dispatchers.IO) {
        release()
        val spec = LocalVoiceModels.supertonicSpec
        val dir = File(context.filesDir, spec.targetDir)
        dir.deleteRecursively()
        mutableState.value = TtsModelState.Absent
    }

    private fun fail(reason: String) {
        lastFailureLogged = reason
        mutableState.value = TtsModelState.Failed(reason)
    }
}
