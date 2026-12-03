package au.com.shiftyjelly.pocketcasts.voicecontrol.tts

import android.content.Context
import au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelManager
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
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
 *
 * ONE owner: admission, epoch, publish, release, delete and every state write
 * run on a single dedicated thread ([ownerDispatcher]). Release bumps the
 * epoch AT ADMISSION — synchronously, from any thread — so a running or
 * queued load sees the revocation; a revoked load destroys its own engine and
 * leaves a settled state (Released/Absent), never Loading. Because the owner
 * is single-threaded, the publish/release decision cannot interleave: a load
 * posted after a release runs after release settled, so a stale load can
 * never publish after ownership changed. `CancellationException` propagates —
 * a cancelled caller is never recorded as a failure.
 */
open class LocalVoiceModelController(
    private val context: Context,
    private val modelManager: ModelManager,
    private val cache: PhraseCache,
    private val numThreads: Int = 2,
    private val playbackBufferRecorder: PlaybackBufferRecorder? = null,
    /** Engine construction seam for tests; production builds the sherpa engine. */
    private val engineFactory: (dir: File, numThreads: Int) -> SupersessionAwareLocalTts = { dir, threads ->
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

    /** The single-threaded owner of every controller state change. */
    private val owner = Executors.newSingleThreadExecutor { r -> Thread(r, "local-voice-model-owner").apply { isDaemon = true } }
    private val ownerDispatcher = owner.asCoroutineDispatcher()

    /** The resident engine, or null when no model is loaded. Written only on the owner. */
    @Volatile private var residentEngine: SupersessionAwareLocalTts? = null

    /** Which model the resident engine holds (release-version name). Written only on the owner. */
    @Volatile private var residentModelName: String? = null

    /** Bumped by release/delete at admission; a load whose epoch is stale never publishes. */
    private val epoch = AtomicLong()

    /** Set by the Settings delete; suppresses auto-load until an explicit download. */
    @Volatile private var userDeleted = runCatching { prefs.getBoolean(PREF_KEY_DELETED, false) }.getOrDefault(false)

    private val prefs get() = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val mutableState = MutableStateFlow<TtsModelState>(TtsModelState.Absent)
    val state: StateFlow<TtsModelState> = mutableState
    override val currentState: TtsModelState get() = mutableState.value

    /** The engine when the model is loaded, for the routing layer. */
    override fun loadedEngine(): SupersessionAwareLocalTts? = if (mutableState.value is TtsModelState.Loaded) residentEngine else null

    /**
     * The verified release's total size in bytes (the Settings row's size), or
     * null when nothing verified is installed.
     */
    fun installedSizeBytes(): Long? = modelManager.localVoiceReleaseBytes()

    /** The state a revoked load must settle to (never Loading). */
    private fun settledState(): TtsModelState = if (userDeleted) TtsModelState.Absent else TtsModelState.Released

    /**
     * Loads the Supertonic model if it is not resident: verifies the on-disk
     * copy, downloads through [ModelManager] when missing, then constructs the
     * native engine. Returns the resident engine, or null with the state set
     * to [TtsModelState.Failed]. All of this runs on the owner thread, so a
     * concurrent caller coalesces on the finished load and a [release]/[delete]
     * revocation is observed at every checkpoint.
     */
    override suspend fun ensureLoaded(force: Boolean): SupersessionAwareLocalTts? = withContext(ownerDispatcher) {
        loadedEngine()?.let { return@withContext it }
        if (!force && userDeleted) return@withContext null
        val myEpoch = epoch.get()
        mutableState.value = TtsModelState.Loading
        try {
            if (!modelManager.isLocalVoiceModelVerified()) {
                mutableState.value = TtsModelState.Downloading(0)
                // Surface the downloader's real percent in the state (and the
                // Settings row) while the install runs.
                val progressJob = launch {
                    modelManager.ttsInstall.collect { progress ->
                        if (progress != null) mutableState.value = TtsModelState.Downloading(progress.percent)
                    }
                }
                val result = try {
                    modelManager.ensureLocalVoiceModel()
                } finally {
                    progressJob.cancel()
                }
                if (result.isFailure) {
                    fail("download failed: ${result.exceptionOrNull()?.message}")
                    return@withContext null
                }
            }
            if (epoch.get() != myEpoch) {
                mutableState.value = settledState()
                return@withContext null
            }
            val engine = engineFactory(modelManager.ttsDir, numThreads)
            if (epoch.get() != myEpoch) {
                // Ownership changed while we built: this engine never becomes
                // resident. Destroy it; its worker has not started anything, so
                // direct release is safe.
                engine.release()
                mutableState.value = settledState()
                return@withContext null
            }
            residentEngine = engine
            residentModelName = LocalVoiceModels.SUPER_TONIC_RELEASE_NAME
            mutableState.value = TtsModelState.Loaded
            engine
        } catch (e: CancellationException) {
            mutableState.value = settledState()
            throw e
        } catch (t: Throwable) {
            fail(t.message ?: t.javaClass.simpleName)
            null
        }
    }

    /** Explicit download from the Settings row (clears a sticky user delete). */
    fun download() {
        userDeleted = false
        runCatching { prefs.edit().putBoolean(PREF_KEY_DELETED, false).apply() }
        CoroutineScope(Dispatchers.IO).launch { ensureLoaded(force = true) }
    }

    /** Release the resident model (voice-control stop or memory pressure). */
    override fun release() {
        // Admission revocation: every checkpoint of a running or queued load
        // observes this immediately, from any thread.
        epoch.incrementAndGet()
        // The clear runs on the owner, so it cannot interleave with a load's
        // final check + publish (that decision lives on the same thread).
        owner.execute {
            residentEngine?.let { engine ->
                engine.release()
                cache.evictModel(residentModelName ?: "")
            }
            residentEngine = null
            residentModelName = null
            if (mutableState.value is TtsModelState.Loaded || mutableState.value is TtsModelState.Loading) {
                mutableState.value = TtsModelState.Released
            }
        }
    }

    /**
     * Delete the model (Settings row): revokes in-flight loads, releases it if
     * resident, drops its cache entries and removes the verified files, and
     * STICKS — the preference persists across process restarts, and nothing
     * auto-downloads again until the user's row does.
     */
    override suspend fun delete() = withContext(ownerDispatcher) {
        userDeleted = true
        runCatching { prefs.edit().putBoolean(PREF_KEY_DELETED, true).apply() }
        epoch.incrementAndGet()
        residentEngine?.let { engine ->
            engine.release()
            cache.evictModel(residentModelName ?: "")
        }
        residentEngine = null
        residentModelName = null
        modelManager.ttsDir.deleteRecursively()
        mutableState.value = TtsModelState.Absent
    }

    private fun fail(reason: String) {
        mutableState.value = TtsModelState.Failed(reason)
    }

    private companion object {
        const val PREFS_NAME = "auris_voice_control"
        const val PREF_KEY_DELETED = "local_voice_deleted"
    }
}
