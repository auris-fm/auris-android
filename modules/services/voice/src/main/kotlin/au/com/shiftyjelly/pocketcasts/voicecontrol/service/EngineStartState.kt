package au.com.shiftyjelly.pocketcasts.voicecontrol.service

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import timber.log.Timber

/**
 * One object carries a start attempt's identity, its job and its state: the session. "Started"
 * means a current session exists, it committed, and its job is alive — there is no separate flag
 * that can drift. Commit and termination both act only on their own session, so a stale callback
 * is a no-op by construction.
 *
 * The engine has a single starter — the mode-flow collector — and a `StateFlow` collector is
 * sequential, so one start can never overlap another and no start lock is needed. What a start
 * can do is suspend in the backend readiness wait and outlive the state that justified it: a gate
 * loss or teardown supersedes the pending session, and the suspended start abandons instead of
 * committing capture.
 */
internal class EngineStartState {

    /**
     * Session identity allocator. The name is retained because harnesses probe it reflectively;
     * it is the source of unique session ids, not a parallel gate — every gate reads the session
     * object itself.
     */
    private val startGeneration = AtomicInteger(0)

    internal class Session internal constructor(val id: Int) {
        /** The engine session's job; its liveness IS the engine running once committed. */
        @Volatile
        var job: Job? = null

        @Volatile
        var committed: Boolean = false
    }

    @Volatile
    private var current: Session? = null

    /** A live session that committed and whose job is still active — nothing else. */
    val isStarted: Boolean
        get() = current?.let { it.committed && it.job?.isActive != false } == true

    /** Opens a new session and makes it current, superseding any pending predecessor. */
    fun beginAttempt(): Session = Session(startGeneration.incrementAndGet()).also { current = it }

    /** True while [session] is still THE session, pending or committed. */
    fun isCurrent(session: Session): Boolean = current === session

    /** The current session's id for trace owner fields; 0 when no session exists. */
    fun currentSessionId(): Int = current?.id ?: 0

    /** Termination acts only on its own session: stale callbacks are no-ops by construction. */
    fun owns(session: Session): Boolean = current === session && session.committed

    /**
     * Runs [start] with the attempt's session unless the engine is already running; a commit
     * binds the session's job, so liveness derives from the job from that exact moment. The
     * commit happens synchronously in the caller's continuation — before any main-dispatched
     * termination callback can run — so "died right after attachment" cannot slip between
     * commit and observation. Returns true when the engine is running afterwards, false when
     * [start] reported failure.
     *
     * [onStarted] runs *after* the commit, so a throw from a post-start side effect (the
     * listening earcon, the foreground notification) cannot un-commit the session. The caller
     * uses the result to decide between handing an acquired stream to the engine and releasing
     * it; a failure here must never release a stream the engine already owns.
     */
    suspend fun startIfNotRunning(
        onStarted: suspend () -> Unit = {},
        start: suspend (Session) -> Pair<Boolean, Job?>,
    ): Boolean {
        if (isStarted) return true
        val session = beginAttempt()
        val (committed, job) = start(session)
        if (committed) {
            session.committed = true
            session.job = job
            try {
                onStarted()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "[VoicePipeline] post-start side effect failed")
            }
        }
        return committed
    }

    /**
     * Supersedes a start that is still pending (there may be no running engine yet), so a gate
     * loss cannot be followed by a stale start committing capture. A committed session stays
     * current: its termination must be observable, not dropped as stale.
     */
    fun invalidatePendingStart() {
        current?.let { if (!it.committed) current = null }
    }

    /** Marks the engine stopped: no current session remains. */
    fun onStopped() {
        current = null
    }
}
