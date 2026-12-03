package au.com.shiftyjelly.pocketcasts.voicecontrol.service

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import timber.log.Timber

/**
 * Whether the ASR engine is running, and whether a start that is still suspended has been
 * superseded.
 *
 * The engine has a single starter — the mode-flow collector — and a `StateFlow` collector is
 * sequential, so one start can never overlap another and no start lock is needed. What a start can
 * do is suspend in the backend readiness wait and outlive the state that justified it, so the
 * generation is bumped by a stop or a gate loss and the suspended start abandons instead of
 * committing capture.
 */
internal class EngineStartState {

    private val startGeneration = AtomicInteger(0)

    // LIVENESS IS DERIVED, NOT STORED (silent-death finding, Pixel thread dump): the committed
    // flag alone can drift from reality when the engine session's job ends without the service's
    // termination callback observing it — "already started" then suppresses every restart
    // trigger. The bound session job is the authority: a dead job un-starts the engine even if
    // no callback ever ran. No bound session (tests, or the window between commit and bind)
    // falls back to the flag.
    @Volatile
    private var session: Job? = null

    @Volatile
    private var committed: Boolean = false

    /** The generation whose start actually committed a session; -1 until one does. */
    @Volatile
    private var committedGeneration: Int = -1

    val isStarted: Boolean
        get() = committed && session?.isActive != false

    /**
     * Binds the engine session's job so liveness is derived from it. Called by the service once
     * the start committed and the engine handed back its session; binding an already-completed
     * job immediately reports not-started.
     */
    fun bindSession(job: Job) {
        session = job
    }

    /**
     * True when [generation]'s start actually committed a session, even if that session has
     * since died and liveness has already cleared. The termination handler gates on this: a
     * start that FAILED never committed anything, so its job completion is not a termination.
     */
    fun everCommitted(generation: Int): Boolean = committedGeneration == generation

    /** The generation to capture before a start attempt; validate it with [isCurrent]. */
    fun generation(): Int = startGeneration.get()

    /** True while [generation] has not been superseded by [invalidatePendingStart] or [onStopped]. */
    fun isCurrent(generation: Int): Boolean = startGeneration.get() == generation

    /**
     * Runs [start] unless the engine is already running, then runs [onStarted] once. Returns true
     * when the engine is running afterwards, false when [start] reported failure.
     *
     * [onStarted] runs *after* the started state is recorded, so a throw from a post-start side
     * effect (the listening earcon, the foreground notification) cannot un-set it. The caller uses
     * the result to decide between handing an acquired stream to the engine and releasing it; a
     * failure here must never release a stream the engine already owns.
     */
    suspend fun startIfNotRunning(
        onStarted: suspend () -> Unit = {},
        start: suspend () -> Boolean,
    ): Boolean {
        if (isStarted) return true
        val started = start()
        if (started) {
            committed = true
            committedGeneration = startGeneration.get()
            // The new session is not bound yet: any stale job from a previous session must not
            // keep reporting the freshly committed engine as dead.
            session = null
            try {
                onStarted()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "[VoicePipeline] post-start side effect failed")
            }
        }
        return started
    }

    /**
     * Abandons any start that is still suspended (there may be no running engine yet), so a gate
     * loss cannot be followed by a stale start committing capture. Leaves [isStarted] untouched.
     */
    fun invalidatePendingStart() {
        startGeneration.incrementAndGet()
    }

    /** Marks the engine stopped and abandons any pending start. */
    fun onStopped() {
        startGeneration.incrementAndGet()
        committed = false
        session = null
    }
}
