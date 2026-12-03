package au.com.shiftyjelly.pocketcasts.voicecontrol.service

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlin.coroutines.CoroutineContext
import timber.log.Timber

/**
 * ONE OWNER — and the ONLY WRITER — of the engine session lifecycle. Every transition — start,
 * attached, committed, job ended, supersede, stop — is an event on this owner's queue, processed
 * in order by a single coroutine on a `limitedParallelism(1)` dispatcher, with non-suspending
 * transitions. The session is a small state machine: `Starting → Live(job) → Ended`. `Live`
 * requires a real, active job.
 *
 * Callers NEVER write session state: they post events and await acknowledgements. [beginAttempt]
 * and [commit] suspend until the consumer has accepted or rejected the transition and return the
 * accepted result, so the service acts only on what the owner confirmed. A release is ONE
 * transition: the slot clears and the accounting callback runs inside the same [Event.Ended]
 * processing that makes a successor possible — nothing runs in between.
 *
 * The owner is bound to the service lifetime via [parentJob]: when the service scope is
 * cancelled, the actor dies with it. Teardown posts [Event.StopRequested] and settles BEFORE the
 * engine is cancelled, so an intentional stop is processed in order and never accounted as
 * runtime death.
 *
 * Because the queue processes events in order, "died before commit" and "replacement before the
 * old callback" are ordinary sequences, not races: an `Ended` for a session that attached but
 * never committed still spends the restart credit (the stream was live), while an `Ended` for a
 * session that never attached is a failed start and spends nothing. A restart cannot begin until
 * the current session's `Ended` has been processed — that is where budget and accounting happen.
 */
internal class EngineSessionLifecycle(
    private val onSessionEnded: (Session) -> Unit,
    // The service binds the actor to its own scope: the owner lives exactly as long as the
    // service. Tests pass the shared test scheduler and no parent.
    private val parentJob: Job? = null,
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
        /** A start attempt requests acceptance; the consumer installs it or rejects it. */
        data class StartRequested(val session: Session, val ack: CompletableDeferred<Session?>) : Event

        /** The confirmed stream attached to the native pipeline. */
        data class Attached(val session: Session) : Event

        /** The start lambda succeeded; the session takes its job. A dead job lands as Ended. */
        data class Committed(
            val session: Session,
            val job: Job,
            val atMs: Long,
            val ack: CompletableDeferred<Boolean>,
        ) : Event

        /** The session's job completed. The ONLY thing the completion handler posts. */
        data class Ended(val session: Session) : Event

        /** A start that is still pending is superseded (gate loss, teardown). */
        data object SupersedeRequested : Event

        /** An intentional stop: the session's death is ours, not a termination callback's. */
        data object StopRequested : Event

        /** Queue-drain marker for [settle]; carries an ack channel. */
        data class Drained(val ack: Channel<Unit>) : Event
    }

    // ACTOR STATE — written ONLY by the consumer coroutine; published via @Volatile for readers.
    @Volatile
    private var current: Session? = null

    @Volatile
    private var attached = false

    @Volatile
    private var phase: Phase = Phase.Idle

    private val events = Channel<Event>(Channel.UNLIMITED)
    private val actorScope = CoroutineScope(actorDispatcher + SupervisorJob(parentJob))

    init {
        actorScope.launch {
            for (event in events) process(event)
        }
    }

    /**
     * Opens a start attempt and suspends until the consumer accepts it. Returns the accepted
     * session (installed as current, `Starting`), or null when the owner rejected the start —
     * a stop already processed. The caller writes nothing.
     */
    suspend fun beginAttempt(): Session? {
        val session = Session(startGeneration.incrementAndGet())
        val ack = CompletableDeferred<Session?>()
        events.trySend(Event.StartRequested(session, ack))
        return ack.await()
    }

    /** The stream attached; recorded so a subsequent Ended is a death, not a failed start. */
    fun markAttached(session: Session) {
        events.trySend(Event.Attached(session))
    }

    /**
     * The start lambda succeeded: offer the session its job and suspend for the consumer's
     * verdict. True only when the session was accepted as `Live` with an ACTIVE job — the caller
     * publishes listening and plays the cue ONLY on that. False when the session was superseded,
     * stopped, or its job already died (that death is accounted here, in this transition).
     */
    suspend fun commit(session: Session, job: Job, atMs: Long): Boolean {
        val ack = CompletableDeferred<Boolean>()
        events.trySend(Event.Committed(session, job, atMs, ack))
        return ack.await()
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
     * while the start was suspended, not a stale snapshot — and in teardown so the stop is
     * processed, in order, before the engine is cancelled.
     */
    suspend fun settle() {
        val drained = Channel<Unit>(1)
        events.trySend(Event.Drained(drained))
        drained.receive()
    }

    private fun process(event: Event) {
        when (event) {
            is Event.StartRequested -> {
                if (phase == Phase.Idle) {
                    current = event.session
                    attached = false
                    phase = Phase.Starting
                    event.ack.complete(event.session)
                } else {
                    // A stop processed ahead of this start, or an existing session: rejected.
                    event.ack.complete(null)
                }
            }

            is Event.Attached -> {
                if (current === event.session && phase == Phase.Starting) attached = true
            }

            is Event.Committed -> {
                if (current !== event.session) {
                    event.ack.complete(false) // superseded or stopped before commit
                    return
                }
                event.session.job = event.job
                event.session.committedAtMs = event.atMs
                if (event.job.isActive) {
                    phase = Phase.Live
                    event.ack.complete(true)
                } else {
                    // Died between attachment and commit: the stream WAS live, so the death is
                    // observed here with full accounting, and the start is NOT accepted.
                    endSession(event.session, intentional = false)
                    event.ack.complete(false)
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
                    attached = false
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
     * Ends the current session — ONE transition: the state clears and the slot becomes
     * replaceable, and the accounting callback (budget spend, log, recovery nudge, release)
     * runs synchronously in the same processing, on the actor's lane, BEFORE the next event is
     * read. Nothing can start in the gap, because there is no gap.
     */
    private fun endSession(session: Session, intentional: Boolean) {
        session.endedIntentionally = intentional
        current = null
        attached = false
        phase = Phase.Ended
        if (!intentional) onSessionEnded(session)
        phase = Phase.Idle
    }

    /**
     * Runs [start] with a fresh session unless the engine is already running. The queue settles
     * first: a restart cannot begin until the current session's `Ended` has been processed —
     * that is where budget and accounting happen. [start] runs OUTSIDE the owner (readiness,
     * attachment); it posts [markAttached] and [commit] itself and returns the commit's accepted
     * verdict. [onStarted] runs ONLY after an accepted live commit — publishing listening or
     * playing the cue on a rejected or already-ended commit is impossible by construction.
     */
    suspend fun startIfNotRunning(
        onStarted: suspend () -> Unit = {},
        start: suspend (Session) -> Boolean,
    ): Boolean {
        settle()
        if (isStarted) return true
        val session = beginAttempt() ?: return false
        val accepted = start(session)
        if (accepted) {
            settle() // the Committed event must land before side effects sample the state
            try {
                onStarted()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "[VoicePipeline] post-start side effect failed")
            }
        }
        return accepted
    }
}
