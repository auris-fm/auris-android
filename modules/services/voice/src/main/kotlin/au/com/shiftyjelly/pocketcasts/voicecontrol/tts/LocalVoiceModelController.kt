package au.com.shiftyjelly.pocketcasts.voicecontrol.tts

import android.content.Context
import au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelManager
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
 *
 * Ownership is serialized: load, release and delete all run under one
 * [installMutex], and every load captures an epoch that [release]/[delete]
 * bump — so a release or delete during a load REVOKES it (the in-flight load
 * destroys its half-built engine and never publishes), and a stale load can
 * never publish a new engine after ownership changed. The native engine's own
 * release path defers native destruction behind its worker, so a release
 * during native generation waits for the worker to leave the handle.
 */
open class LocalVoiceModelController(
    private val context: Context,
    private val modelManager: ModelManager,
    private val cache: PhraseCache,
    private val numThreads: Int = 2,
    private val playbackBufferRecorder: PlaybackBufferRecorder? = null,
    /** Engine construction seam for tests; production builds the sherpa engine. */
    private val engineFactory: (dir: java.io.File, numThreads: Int) -> SupersessionAwareLocalTts = { dir, threads ->
        LocalVoiceTtsEngine(
            nativeTts = SherpaOfflineTts(modelDir = dir, numThreads = threads),
            audioSink = AudioTrackLocalAudioSink(context),
            phraseCache = cache,
            playbackBufferRecorder = playbackBufferRecorder,
        )
    },
) : LocalModelOwner {

    init {
        require(numThreads > 0)
    }

    /** The resident engine, or null when no model is loaded. */
    @Volatile private var residentEngine: SupersessionAwareLocalTts? = null

    /** Which model the resident engine holds (release-version name). */
    @Volatile private var residentModelName: String? = null

    /** Serializes install/release/delete. */
    private val installMutex = Mutex()

    /** Bumped by release/delete; a load whose epoch is stale never publishes. */
    private val epoch = AtomicLong()

    /** Set by the Settings delete; suppresses auto-load until an explicit download. */
    @Volatile private var userDeleted = false

    private val mutableState = MutableStateFlow<TtsModelState>(TtsModelState.Absent)
    val state: StateFlow<TtsModelState> = mutableState
    override val currentState: TtsModelState get() = mutableState.value

    /** The engine when the model is loaded, for the routing layer. */
    override fun loadedEngine(): SupersessionAwareLocalTts? = if (mutableState.value is TtsModelState.Loaded) residentEngine else null

    /**
     * Loads the Supertonic model if it is not resident: verifies the on-disk
     * copy, downloads through [ModelManager] when missing, then constructs the
     * native engine. Returns the resident engine, or null with the state set
     * to [TtsModelState.Failed]. Concurrent callers coalesce under one lock;
     * a [release]/[delete] that lands mid-load revokes it.
     */
    override suspend fun ensureLoaded(force: Boolean): SupersessionAwareLocalTts? = withContext(Dispatchers.IO) {
        loadedEngine()?.let { return@withContext it }
        if (!force && userDeleted) return@withContext null
        installMutex.withLock {
            // A concurrent caller coalesces on the finished load.
            loadedEngine()?.let { return@withLock it }
            if (!force && userDeleted) return@withLock null
            val myEpoch = epoch.get()
            mutableState.value = TtsModelState.Loading
            try {
                val ready = modelManager.isLocalVoiceModelReady()
                if (!ready) {
                    mutableState.value = TtsModelState.Downloading(0)
                    val result = modelManager.ensureLocalVoiceModel()
                    if (result.isFailure) {
                        fail("download failed: ${result.exceptionOrNull()?.message}")
                        return@withLock null
                    }
                }
                if (epoch.get() != myEpoch) return@withLock null
                val engine = engineFactory(modelManager.ttsDir, numThreads)
                if (epoch.get() != myEpoch) {
                    // Ownership changed while we built: this engine never becomes
                    // resident. Destroy it off the caller's path; its worker has
                    // not started anything, so direct release is safe.
                    engine.release()
                    return@withLock null
                }
                residentEngine = engine
                residentModelName = LocalVoiceModels.SUPER_TONIC_RELEASE_NAME
                mutableState.value = TtsModelState.Loaded
                engine
            } catch (t: Throwable) {
                fail(t.message ?: t.javaClass.simpleName)
                null
            }
        }
    }

    /** Explicit download from the Settings row (clears a sticky user delete). */
    fun download() {
        userDeleted = false
        CoroutineScope(Dispatchers.IO).launch { ensureLoaded(force = true) }
    }

    /** Release the resident model (voice-control stop or memory pressure). */
    override fun release() {
        epoch.incrementAndGet()
        // Best-effort immediate revoke; the state change under the mutex below
        // is what a concurrent load waits on. Release is called from non-suspend
        // paths (service stop, onTrimMemory), so the revocation must not block.
        synchronized(this) {
            residentEngine?.let { engine ->
                engine.release()
                cache.evictModel(residentModelName ?: "")
            }
            residentEngine = null
            residentModelName = null
            if (mutableState.value is TtsModelState.Loaded) mutableState.value = TtsModelState.Released
        }
    }

    /**
     * Delete the model (Settings row): revokes in-flight loads, releases it if
     * resident, drops its cache entries and removes the verified files, and
     * STICKS — nothing auto-downloads again until the user's row does.
     */
    override suspend fun delete() = withContext(Dispatchers.IO) {
        userDeleted = true
        epoch.incrementAndGet()
        installMutex.withLock {
            synchronized(this@LocalVoiceModelController) {
                residentEngine?.let { engine ->
                    engine.release()
                    cache.evictModel(residentModelName ?: "")
                }
                residentEngine = null
                residentModelName = null
            }
            modelManager.ttsDir.deleteRecursively()
            mutableState.value = TtsModelState.Absent
        }
    }

    private fun fail(reason: String) {
        mutableState.value = TtsModelState.Failed(reason)
    }
}
