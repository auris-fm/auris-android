package au.com.shiftyjelly.pocketcasts.voicecontrol.tts

import android.content.Context
import au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelManager
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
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
 * Concurrency design (one owner, one admission lock, no extra flags):
 *
 * - The **admission lock** guards the epoch. Every caller captures its ticket
 *   under that lock on its own thread — the first line of [ensureLoaded] and
 *   [download]; [release] and [delete] bump the epoch and post their owner
 *   step inside the same lock. Owner steps therefore run in ticket order: a
 *   revoker's step never meets an install newer than itself, and a load
 *   holding a newer ticket always runs after it.
 * - **One owner thread** ([ownerDispatcher]) runs every step and every
 *   observable state write; a step suspends only to wait for the install job
 *   and re-checks its ticket after the wait before touching anything.
 * - **At most one install exists, and the controller owns it** (its own
 *   scope, not a child of the first caller, so a cancelled caller only stops
 *   waiting). A new install starts only after the previous one has completed,
 *   cleanup included. Waiters join the job and read the answer from owner
 *   state; nobody consumes a value from it, so there is no stale result.
 *
 * State writes are fenced with [setState]: a write whose ticket has been
 * revoked is dropped, and a revoker's step — ordered after everything older —
 * always writes the settled state. `CancellationException` propagates; a
 * cancelled caller is never recorded as a failure.
 */
class LocalVoiceModelController(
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

    /** The controller's own scope for installs: never a child of a caller. */
    private val scope = CoroutineScope(SupervisorJob() + ownerDispatcher)

    /** Load requests ([requestLoad]): off the owner so prefill never blocks owner steps. */
    private val requestScope = CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)

    /** The resident engine, or null when no model is loaded. Written only on the owner. */
    @Volatile private var residentEngine: SupersessionAwareLocalTts? = null

    /** Which model the resident engine holds (release-version name). Written only on the owner. */
    @Volatile private var residentModelName: String? = null

    /** The one install record; owner only. */
    private class Install(val ticket: Long, val job: kotlinx.coroutines.Job) {
        /** Set by delete before cancelling: only delete discards staging (a release keeps it for resume). */
        var discardStaging = false
    }

    /** Guards the epoch; ticket capture and revocation admission are atomic under it. */
    private val admission = Any()

    /** Bumped by release/delete at admission. Guarded by [admission]. */
    private var epoch = 0L

    /** The install in flight (download + build), or null. Owner only. */
    private var install: Install? = null

    private fun ticket(): Long = synchronized(admission) { epoch }

    /** A ticket-fenced state write; owner only. A revoked ticket writes nothing. */
    private fun setState(t: Long, s: TtsModelState) {
        if (ticket() == t) mutableState.value = s
    }

    /**
     * The user's durable delete choice (spec tts.md §Settings: deleting
     * returns every language to the system voice UNTIL the user downloads it
     * again from the same row). Persisted across process restarts; while it
     * is set the automatic download skips, and only the row's explicit
     * Download clears it. The DISPLAYED state still derives from the
     * verified files on disk.
     */
    @Volatile private var userDeleted =
        runCatching { prefs.getBoolean(PREF_KEY_DELETED, false) }.getOrDefault(false)

    private val prefs get() = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val mutableState = MutableStateFlow<TtsModelState>(TtsModelState.Absent)
    val state: StateFlow<TtsModelState> = mutableState
    override val currentState: TtsModelState get() = mutableState.value

    /**
     * The engine when the model is loaded, for the routing layer. The read is
     * under the admission lock so a reader can never pair a Loaded state with
     * a resident engine that a revoke is about to drop.
     */
    override fun loadedEngine(): SupersessionAwareLocalTts? = synchronized(admission) {
        if (mutableState.value is TtsModelState.Loaded) residentEngine else null
    }

    /**
     * The verified release's total size in bytes (the Settings row's size), or
     * null when nothing verified is installed.
     */
    fun installedSizeBytes(): Long? = modelManager.localVoiceReleaseBytes()

    /**
     * The state ownership settles to after a revoke (never Loading): derived
     * from the verified files on disk — Ready when the full verified set is
     * present, otherwise Absent so Settings offers Download (which resumes).
     * An interrupted first download therefore settles to Absent, never to a
     * Ready look-alike.
     */
    private fun settledState(): TtsModelState = derivedDiskState()

    private fun derivedDiskState(): TtsModelState =
        if (modelManager.isLocalVoiceModelVerified()) TtsModelState.Released else TtsModelState.Absent

    override suspend fun ensureLoaded(force: Boolean): SupersessionAwareLocalTts? = load(ticket(), explicit = force)

    /**
     * Explicit download from the Settings row. The ticket is captured at
     * admission; the load runs on the controller's owner scope (never a child
     * of the caller) and clears the sticky delete on the owner after the
     * ticket check.
     */
    fun download() {
        val t = ticket()
        scope.launch { load(t, explicit = true) }
    }

    /**
     * Ask for a load: the ticket is captured HERE — the router→owner request
     * boundary, before any dispatch — and the load runs on the controller's
     * own scope, so a release landing before the request is dispatched still
     * revokes it. [onLoaded] runs only when the load finished with this very
     * ticket still current.
     */
    override fun requestLoad(onLoaded: suspend (SupersessionAwareLocalTts) -> Unit) {
        val t = ticket()
        requestScope.launch {
            val engine = load(t, explicit = false) ?: return@launch
            onLoaded(engine)
        }
    }

    /**
     * The load/download loop. Ticket captured at admission (before the hop to
     * the owner); every step re-checks it first, so a revoked caller writes
     * nothing. Joins the one in-flight install; after it completes, re-checks
     * and reads the answer from owner state.
     */
    private suspend fun load(admitted: Long, explicit: Boolean): SupersessionAwareLocalTts? {
        var result: SupersessionAwareLocalTts? = null
        withContext(ownerDispatcher) {
            while (true) {
                if (ticket() != admitted) break
                loadedEngine()?.let {
                    result = it
                    break
                }
                if (explicit) {
                    // An explicit download (the row's Download tap) clears the
                    // durable delete — persisted on the owner, after the
                    // ticket check, so Download-then-Delete cannot end loaded
                    // with the preference still set.
                    userDeleted = false
                    runCatching { prefs.edit().putBoolean(PREF_KEY_DELETED, false).apply() }
                } else if (userDeleted) {
                    break
                }
                val op = install?.takeIf { !it.job.isCompleted } ?: startInstall(admitted)
                op.job.join()
                if (op.ticket == admitted) {
                    // Our install finished: the answer is whatever is resident
                    // now (still current).
                    result = residentEngine.takeIf { ticket() == admitted }
                    break
                }
                // An older, revoked install was still unwinding: go round and
                // start ours.
            }
        }
        return result
    }

    /** Starts THE install for ticket [t]; owner only. */
    private fun startInstall(t: Long): Install {
        lateinit var record: Install
        record = Install(t, scope.launch {
            val staging = modelManager.localVoiceStagingDir()
            try {
                if (!modelManager.isLocalVoiceModelVerified()) {
                    setState(t, TtsModelState.Downloading(0))
                    val progress = launch {
                        // Runs on the owner (the scope's dispatcher), so the
                        // fenced write is safe.
                        modelManager.ttsInstall.collect { p -> p?.let { setState(t, TtsModelState.Downloading(it.percent)) } }
                    }
                    try {
                        modelManager.downloadLocalVoiceModelInto(staging)
                    } finally {
                        progress.cancel()
                    }
                    // Revoked mid-download: staging survives unless delete is
                    // what revoked us (ruling: a release must not throw away a
                    // download; the next install resumes from it).
                    if (ticket() != t) return@launch
                    modelManager.promoteLocalVoiceStaging(staging)
                } else {
                    staging.deleteRecursively()
                }
                setState(t, TtsModelState.Loading)
                val built = engineFactory(modelManager.ttsDir, numThreads)
                if (ticket() != t) {
                    built.release()
                    return@launch
                }
                // ONE admission decision: the epoch check
                // and the resident/Loaded publication are one critical
                // section under the admission lock, so no off-owner reader
                // can pair a Loaded state with an engine a revoke drops.
                synchronized(admission) {
                    if (epoch != t) {
                        built.release()
                    } else {
                        residentEngine = built
                        residentModelName = LocalVoiceModels.SUPER_TONIC_RELEASE_NAME
                        mutableState.value = TtsModelState.Loaded
                    }
                }
                if (epoch != t) return@launch
            } catch (e: CancellationException) {
                // The revoker already wrote the settled state.
                throw e
            } catch (e: Throwable) {
                setState(t, TtsModelState.Failed(e.message ?: e.javaClass.simpleName))
            } finally {
                if (record.discardStaging) staging.deleteRecursively()
                synchronized(admission) { if (install === record) install = null }
            }
        })
        install = record
        return record
    }

    /** Release the resident model (voice-control stop or memory pressure). */
    override fun release() {
        synchronized(admission) {
            epoch++
            owner.execute {
                // Cancel any install: its staging SURVIVES (resumable), and
                // its CancellationException writes nothing.
                install?.job?.cancel()
                releaseResident()
                // Reconcile from DISK, unconditionally: whatever actually
                // survived is the state. This also repairs a lost initial
                // derivation (a release that bumped the epoch before the
                // construction-time disk read published would otherwise drop
                // that write and leave a verified install showing Absent).
                // Owner FIFO keeps this write ahead of any later install's.
                mutableState.value = derivedDiskState()
            }
        }
    }

    /**
     * Delete the model (Settings row): revokes in-flight installs, releases
     * the resident engine, drops its cache entries, and removes the verified
     * files AND the staged download. The choice is DURABLE (spec tts.md
     * §Settings): the preference persists across restarts and the automatic
     * download skips while it is set; the row's explicit Download clears it
     * and downloads. The DISPLAYED state derives from the now-empty disk
     * (Absent), so Settings offers Download. Returns only after every
     * install write has ended, so nothing can reappear.
     */
    override suspend fun delete() {
        val step = synchronized(admission) {
            epoch++
            scope.async {
                val t = ticket()
                userDeleted = true
                runCatching { prefs.edit().putBoolean(PREF_KEY_DELETED, true).apply() }
                releaseResident()
                // A partially failed deleteRecursively must not be reported
                // as gone: the state reconciles from whatever survived.
                modelManager.ttsDir.deleteRecursively()
                mutableState.value = derivedDiskState()
                val op = install?.job?.takeIf { !it.isCompleted }
                if (op != null) {
                    install?.discardStaging = true
                    op.cancel()
                } else {
                    modelManager.discardLocalVoiceStaging()
                }
                op
            }
        }
        // Nothing is written after this wait: the install's finally has run.
        step.await()?.join()
    }

    /** Owner only. */
    private fun releaseResident() {
        residentEngine?.let { engine ->
            engine.release()
            cache.evictModel(residentModelName ?: "")
        }
        residentEngine = null
        residentModelName = null
    }

    init {
        // The state is DERIVED FROM DISK at construction (spec ruling): a
        // verified install means Ready, anything else means Absent and
        // Settings offers Download, which resumes. The write is ticket-fenced
        // like every other; the owner runs it before any caller's step (FIFO),
        // so a load admitted at construction still serializes behind it.
        val initialTicket = ticket()
        scope.launch { setState(initialTicket, derivedDiskState()) }
    }

    private companion object {
        const val PREFS_NAME = "auris_voice_control"
        const val PREF_KEY_DELETED = "local_voice_deleted"
    }
}
