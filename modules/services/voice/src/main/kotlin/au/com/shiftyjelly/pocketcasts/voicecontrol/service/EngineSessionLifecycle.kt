package au.com.shiftyjelly.pocketcasts.voicecontrol.service

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.runBlocking
import timber.log.Timber

/**
 * ONE OWNER of the engine session lifecycle. Every transition — start, attached, committed, job
 * ended, stop — is an event on this owner's queue, processed in order by a single coroutine on a
 * `limitedParallelism(1)` dispatcher, with non-suspending transitions. The session is a small
 * state machine: `Starting → Live(job) → Ended`. `Live` requires a real, active job.
 *
 * Model readiness and attachment run OUTSIDE the owner and post results tagged with the session
 * identity. The job's completion handler does nothing except post [Event.Ended].
 *
 * Because the queue processes events in order, "died before commit" and "replacement before the
 * old callback" are ordinary sequences, not races: an `Ended` for a session that attached but
 * never committed still spends the restart credit (the stream was live), while an `Ended` for a
 * session that never attached is a failed start and spends nothing. A restart cannot begin until
 * the current session's `Ended` has been processed — that is where budget and accounting happen.
 */
internal class EngineSessionLifecycle(
    private val onSessionEnded: (Session) -> Unit,
    // Tests run the actor on the shared test scheduler; production uses a confined IO lane.
    actorDispatcher: CoroutineContext = Dispatchers.IO.limitedParallelism(1),
) {
    /**
     * Session identity allocator. The name is retained because harnesses probe it reflectively;
     * it is the source of unique session ids, not a gate — every gate reads the session object
     * or the actor-published state.
     */
    private val startGeneration = AtomicInteger(0)

    internal class Session(val id: Int) {
        /** The engine session's job; `Live` requires an ACTIVE one. Set by [Event.Committed]. */
        var job: Job? = null
            internal set

        /** The moment the session committed; feeds the restart budget's ran_ms. */
        var committedAtMs: Long = 0L
            internal set

        /** How the session ended; read by the service's accounting callback. */
        var endedIntentionally: Boolean = false
            internal set
    }

    /** The published capture state: what the rest of the service reads without suspending. */
    internal enum class Phase { Idle, Starting, Live, Ended }

    internal sealed interface Event {
        /** A start attempt opened a session. */
        data class StartRequested(val session: Session) : Event

        /** The confirmed stream attached to the native pipeline. */
        data class Attached(val session: Session) : Event

        /** The start lambda succeeded; the session takes its job. A dead job lands as Ended. */
        data class Committed(val session: Session, val job: Job, val atMs: Long) : Event

        /** The session's job completed. The ONLY thing the completion handler posts. */
        data class Ended(val session: Session) : Event

        /** A start that is still pending is superseded (gate loss, teardown). */
        data object SupersedeRequested : Event

        /** An intentional stop: the session's death is ours, not a termination callback's. */
        data object StopRequested : Event

        /** Queue-drain marker for [settle]; carries an ack channel. */
        data class Drained(val ack: Channel<Unit>) : Event
    }

    // Actor state — written ONLY by the actor coroutine; published via @Volatile for readers.
    @Volatile
    private var current: Session? = null

    @Volatile
    private var attached = false

    @Volatile
    private var phase: Phase = Phase.Idle

    // Termination accounting is re-armed by the service after each processed death, mirroring
    // the old budget flow. The actor only reports; it never spends.
    private val events = Channel<Event>(Channel.UNLIMITED)
    private val actorScope = CoroutineScope(actorDispatcher + SupervisorJob())

    init {
        actorScope.launch {
            for (event in events) process(event)
        }
    }

    /** Allocates a session and makes it current (Starting). Synchronous allocation, ordered post. */
    fun beginAttempt(): Session =
        Session(startGeneration.incrementAndGet()).also { session ->
            current = session
            attached = false
            phase = Phase.Starting
            events.trySend(Event.StartRequested(session))
        }

    /** The stream attached; recorded so a subsequent Ended is a death, not a failed start. */
    fun markAttached(session: Session) {
        events.trySend(Event.Attached(session))
    }

    /** The start lambda succeeded: commit the session with its job (a dead job lands as Ended). */
    fun commit(session: Session, job: Job, atMs: Long) {
        events.trySend(Event.Committed(session, job, atMs))
    }

    /** The ONLY thing the job's completion handler does. */
    fun postEnded(session: Session) {
        events.trySend(Event.Ended(session))
    }

    /** Supersedes a start that is still pending (gate loss, teardown). */
    fun supersedePending() {
        events.trySend(Event.SupersedeRequested)
    }

    /** An intentional stop: no termination accounting for this session's death. */
    fun stop() {
        events.trySend(Event.StopRequested)
    }

    /** True while [session] is still THE current session, pending or live. */
    fun isCurrent(session: Session): Boolean = current === session

    /** The current session's id for trace owner fields; 0 when no session exists. */
    fun currentSessionId(): Int = current?.id ?: 0

    /** Test visibility: the current session reference, without reflection. */
    internal val currentSessionForTest: Session?
        get() = current

    /** Whether the engine is running: exactly the `Live` phase. */
    val isStarted: Boolean
        get() = phase == Phase.Live

    /**
     * Suspends until every event posted so far has been processed. Used after a suspension in
     * the start path so the session-identity checks observe supersede/stop events that landed
     * while the start was suspended, not a stale snapshot.
     */
    suspend fun settle() {
        val drained = Channel<Unit>(1)
        events.trySend(Event.Drained(drained))
        drained.receive()
    }

    private fun process(event: Event) {
        when (event) {
            is Event.StartRequested -> {
                // beginAttempt already installed the session synchronously; nothing to change.
            }

            is Event.Attached -> {
                if (current === event.session && phase == Phase.Starting) attached = true
            }

            is Event.Committed -> {
                if (current !== event.session) return // superseded or stopped before commit
                event.session.job = event.job
                event.session.committedAtMs = event.atMs
                if (event.job.isActive) {
                    phase = Phase.Live
                } else {
                    // Died between attachment and commit: the stream WAS live, so the death is
                    // observed here with full accounting rather than dropped.
                    endSession(event.session, intentional = false)
                }
            }

            is Event.Ended -> {
                if (current !== event.session) return // already ended, superseded, or replaced
                when {
                    phase == Phase.Live -> endSession(event.session, intentional = false)
                    // Attached but never committed: died at the commit boundary. The stream was
                    // live, so this is a death with accounting, not a failed start.
                    phase == Phase.Starting && attached -> endSession(event.session, intentional = false)
                    // Never attached: a failed start. Its own failure path reports; no accounting.
                    else -> endSession(event.session, intentional = true)
                }
            }

            is Event.SupersedeRequested -> {
                if (phase == Phase.Starting) {
                    current = null
                    phase = Phase.Idle
                }
            }

            is Event.StopRequested -> {
                if (phase == Phase.Live || phase == Phase.Starting) {
                    endSession(current ?: return, intentional = true)
                }
            }

            is Event.Drained -> event.ack.trySend(Unit)
        }
    }

    /**
     * Ends the current session: the state clears first (a restart decision made by the
     * accounting callback sees an ended session, never a live one), then the accounting callback
     * runs on the actor's lane — non-suspending, quick (budget spend, log, recovery nudge).
     */
    private fun endSession(session: Session, intentional: Boolean) {
        session.endedIntentionally = intentional
                    current = null
            attached = false
            phase = Phase.Ended
        if (!intentional) onSessionEnded(session)
    }

    /**
     * Runs [start] with a fresh session unless the engine is already running. The queue settles
     * first: a restart cannot begin until the current session's `Ended` has been processed —
     * that is where budget and accounting happen. [start] runs OUTSIDE the owner (readiness,
     * attachment) and commits through [commit] itself; it returns false on failure.
     *
     * [onStarted] runs after the start lambda reported success, so a throw from a post-start
     * side effect (the listening earcon, the foreground notification) cannot un-commit the
     * session. The caller uses the result to decide between handing an acquired stream to the
     * engine and releasing it; a failure here must never release a stream the engine owns.
     */
    suspend fun startIfNotRunning(
        onStarted: suspend () -> Unit = {},
        start: suspend (Session) -> Boolean,
    ): Boolean {
        settle()
        if (isStarted) return true
        val session = beginAttempt()
        val committed = start(session)
        if (committed) {
            settle() // the Committed event must land before side effects sample the state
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
}
