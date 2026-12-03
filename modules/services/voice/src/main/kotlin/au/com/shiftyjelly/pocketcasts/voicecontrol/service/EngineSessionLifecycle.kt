package au.com.shiftyjelly.pocketcasts.voicecontrol.service

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import timber.log.Timber

/**
 * ONE OWNER of the engine session lifecycle, ON MAIN. State is written ONLY by [drain] on the
 * Main thread; every other thread only posts into a thread-safe FIFO (which schedules a drain on
 * Main). Main callers post and drain inline — no suspended receiver that an inline drain could
 * overtake, no acks, no registries: shutdown is an inline Main call that closes the queue,
 * drains what is already there and applies the stop; later posts fail and a post after shutdown
 * returns false.
 *
 * The owner STARTS the engine: the caller does the suspending readiness wait, posts
 * `StartRequested` (via [start]) and awaits the Boolean outcome — used only for its failure
 * log. The engine's native paths post into the owner: `onAttached` just before the attachment
 * completes, and the job's completion handler posts `Ended`. Publication (start clock, capture
 * state, cue, notification) happens only inside the `Starting → Live` transition; death
 * accounting happens only at `Live + Ended`, with `ran_ms` measured from ATTACH time so an
 * attach-then-die loop counts as fast deaths and the budget withholds the restart.
 *
 * States: `Idle → Starting(s, job) → Live(s, job) → Idle`.
 */
internal class EngineSessionLifecycle(
    private val actions: Actions,
    mainDispatcher: CoroutineContext = Dispatchers.Main.immediate,
) {
    /** Main-confined side effects the owner invokes inside transitions; implemented by the service. */
    internal interface Actions {
        /** Gate + route + confirm + engine start. Returns the engine job, or null when refused. */
        fun startEngine(session: Session): Job?

        /** Stop the engine process for the current session (intentional stop, Live). */
        fun stopEngineSession()

        fun publishLive(session: Session)

        /** Starting but the gate no longer allows: stop the engine, release the stream. */
        fun stopEngineAndRelease()

        /** A start that ended before attaching: release the stream it does not own. */
        fun releaseRouting()

        /** `Live + Ended`: budget from attach-time `ranMs`, capture-stopped log, release, nudge. */
        fun onDeath(session: Session, ranMs: Long)

        /** Intentional stop or shutdown while Live: the stopped log is the stop path's own. */
        fun onStoppedLog()

        fun isGateAllowed(): Boolean
    }

    internal class Session(val id: Int) {
        var job: Job? = null
            internal set

        /** The moment the native attach confirmed (the `Starting → Live` transition). */
        var attachedAtMs: Long = 0L
            internal set
    }

    internal enum class Phase { Idle, Starting, Live }

    internal enum class StopReason { /** The observer's eligibility stop; admission stays open. */ Eligibility, /** User or teardown stop; admission stays open until [shutdown]. */ Intentional }

    private sealed interface Event {
        data class StartRequested(val result: CompletableDeferred<Boolean>) : Event
        data class Attached(val session: Session) : Event
        data class Ended(val session: Session) : Event
        data class Stop(val reason: StopReason, val result: CompletableDeferred<Boolean>) : Event
        data object Shutdown : Event
    }

    // ACTOR STATE — written ONLY by drain() on Main. startedOrStartingId is the @Volatile mirror
    // for off-Main readers (the observer's startedOrStarting predicate).
    private var phase: Phase = Phase.Idle
    private var session: Session? = null

    @Volatile
    private var liveOrStarting = false

    @Volatile
    private var currentSessionId = 0

    private val queue = ConcurrentLinkedQueue<Event>()

    @Volatile
    private var closed = false
    private val draining = AtomicBoolean(false)
    private val drainScope = CoroutineScope(mainDispatcher + SupervisorJob())

    private fun scheduleDrain() {
        // Main.immediate runs this undispached (inline) when already on Main; other threads
        // hand it to the Main dispatcher. The drain guard makes either path safe and
        // non-re-entrant.
        drainScope.launch { drain() }
    }

    private fun drain() {
        while (!closed) {
            if (!draining.compareAndSet(false, true)) return
            try {
                while (true) {
                    val event = queue.poll() ?: break
                    try {
                        process(event)
                    } catch (t: Throwable) {
                        // A throwing action must not kill the consumer: the state was already
                        // updated before the action ran, and the next event is still processed.
                        Timber.e(t, "[VoicePipeline] lifecycle action failed")
                    }
                }
            } finally {
                draining.set(false)
            }
            if (queue.isEmpty()) return
        }
    }

    private fun process(event: Event) {
        when (event) {
            is Event.StartRequested -> {
                val current = session
                if (phase != Phase.Idle || current != null) {
                    event.result.complete(false)
                    return
                }
                val next = Session(currentSessionId + 1)
                activeStart = event.result
                val job = actions.startEngine(next)
                if (job == null) {
                    // The refusal released whatever it opened; nothing to clean up here.
                    event.result.complete(false)
                    return
                }
                next.job = job
                phase = Phase.Starting
                session = next
                liveOrStarting = true
                currentSessionId = next.id
            }

            is Event.Attached -> {
                val current = session
                if (phase != Phase.Starting || current !== event.session) return
                if (!actions.isGateAllowed()) {
                    actions.stopEngineAndRelease()
                    toIdle(current)
                    settleStart(false)
                    return
                }
                current.attachedAtMs = android.os.SystemClock.elapsedRealtime()
                phase = Phase.Live
                actions.publishLive(current)
                settleStart(true)
            }

            is Event.Ended -> {
                val current = session
                if (current !== event.session) return // stale callback
                when (phase) {
                    // Died before the native attach: a failed start, no accounting.
                    Phase.Starting -> {
                        actions.releaseRouting()
                        toIdle(current)
                        settleStart(false)
                    }
                    // The death: ONE accounting site. ran_ms measures from attach time, so an
                    // attach-then-die loop counts as fast deaths and the budget withholds.
                    Phase.Live -> {
                        val ranMs = android.os.SystemClock.elapsedRealtime() - current.attachedAtMs
                        toIdle(current)
                        actions.onDeath(current, ranMs)
                    }
                    Phase.Idle -> Unit
                }
            }

            is Event.Stop -> {
                val current = session
                when (phase) {
                    // The STOP callers (observer Off branch, stopEngine) own their
                    // reason-specific capture-stopped logs; the owner does not log here.
                    Phase.Live -> {
                        actions.stopEngineSession()
                        actions.releaseRouting()
                        toIdle(current!!)
                    }
                    Phase.Starting -> {
                        actions.stopEngineAndRelease()
                        toIdle(current!!)
                    }
                    Phase.Idle -> Unit
                }
                settleStart(false)
            }

            is Event.Shutdown -> {
                val current = session
                when (phase) {
                    Phase.Live -> {
                        actions.stopEngineSession()
                        actions.onStoppedLog()
                        actions.releaseRouting()
                        toIdle(current!!)
                    }
                    Phase.Starting -> {
                        actions.stopEngineAndRelease()
                        toIdle(current!!)
                    }
                    Phase.Idle -> Unit
                }
            }
        }
    }

    private fun toIdle(ended: Session) {
        ended.job = null
        session = null
        phase = Phase.Idle
        liveOrStarting = false
    }

    /** The outstanding start's verdict; completed by whichever transition resolves the attempt. */
    private var activeStart: CompletableDeferred<Boolean>? = null

    private fun settleStart(accepted: Boolean) {
        activeStart?.complete(accepted)
        activeStart = null
    }

    /**
     * Posts `StartRequested` and awaits the owner's verdict: the drain runs inline on Main for
     * the start transition, but the verdict settles only when the session reaches a terminal
     * transition (attach, pre-attach death, gate-lost attach, or stop), so the caller — always
     * a Main coroutine — suspends until then. Used only for the caller's failure log.
     */
    suspend fun start(): Boolean {
        val result = CompletableDeferred<Boolean>()
        if (!post(Event.StartRequested(result))) return false
        return result.await()
    }

    /** Posted by the engine's native attach path, just before the attachment completes. */
    fun postAttached(session: Session) {
        post(Event.Attached(session))
    }

    /** The ONLY thing the engine job's completion handler does. */
    fun postEnded(session: Session) {
        post(Event.Ended(session))
    }

    /** The observer's eligibility stop: admission stays open so capture can start again. */
    fun stopEligibility() {
        post(Event.Stop(StopReason.Eligibility, CompletableDeferred()))
    }

    /** An intentional stop (user or teardown stop path): admission stays open until [shutdown].
     *  The CALLER owns the stop's capture-stopped log and trace; the owner only ends the session. */
    fun stopIntentional() {
        post(Event.Stop(StopReason.Intentional, CompletableDeferred()))
    }

    /**
     * Inline Main shutdown: closes admission FIRST, then drains whatever is already queued, then
     * applies the stop. Nothing waits; a later post fails; a start posted after this returns
     * false from the post itself.
     */
    fun shutdown() {
        closed = true
        drain()
        process(Event.Shutdown)
    }

    private fun post(event: Event): Boolean {
        if (closed) return false
        queue.add(event)
        scheduleDrain()
        return true
    }

    /** Closes admission: posts fail, start verdicts are refused, pending events still settle. */
    fun closeAdmission() {
        closed = true
    }

    /** Whether a session exists and is Starting or Live — the @Volatile mirror for off-Main readers. */
    val startedOrStarting: Boolean
        get() = liveOrStarting

    /** Whether the engine is running: exactly the `Live` phase. */
    val isStarted: Boolean
        get() = phase == Phase.Live

    /** The current session's id for trace owner fields; 0 when no session exists. */
    fun currentSessionId(): Int = currentSessionId

    /** Test visibility: the current session reference. */
    internal val currentSessionForTest: Session?
        get() = session
}
