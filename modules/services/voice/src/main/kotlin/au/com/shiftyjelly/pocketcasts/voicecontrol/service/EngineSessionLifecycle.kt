package au.com.shiftyjelly.pocketcasts.voicecontrol.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import timber.log.Timber
import au.com.shiftyjelly.pocketcasts.voicecontrol.mode.ListeningMode

/**
 * ONE OWNER of the engine session lifecycle, ON MAIN. The queue is a `Channel(UNLIMITED)`;
 * admission is a single `trySend` — failure (channel closed) returns false, so admission and
 * close share one boundary and there is NO closed flag and no cross-thread drain flag.
 *
 * The drain runs INLINE on Main: a Main poster calls [drain] directly, an
 * off-Main poster always hands [drain] to the Main hook and never skips — so there is no lost
 * wakeup and no consumer coroutine whose stop could land after teardown has moved on. The
 * service's stop paths can assume a stop is applied when the posting call returns.
 *
 * THE OWNER LAUNCHES THE START. An active-mode emission posts
 * `StartRequested(mode)`; nothing launches starts from the collector. The owner admits from
 * Idle only (`Idle → Starting`): the restart credit is spent at admission and the ONE start
 * job — readiness, then the native start — is the job [Actions.admitStart] returns. A post
 * while Starting or Live just updates the pending mode; attach uses the owner's current mode.
 * An eligibility stop in Starting cancels that job and runs the Starting row; a late
 * `BeginEngine` or callback from a cancelled job carries its session ticket and is ignored.
 * That leaves one attempt by construction. THE CALLER WRITES NOTHING: publication (capture
 * flag, start clock, mode, cue, notification, trace) happens only inside the owner's
 * transitions, and cleanup (capture off, release) happens in the owner's Idle transitions.
 *
 * Shutdown (Main, the onDestroy path) sends `Shutdown`, closes the channel and drains: the
 * closed channel still hands out what it holds, in order, with `Shutdown` last; a
 * `StartRequested` after that settles false without starting the engine, and later posts fail
 * at `trySend` — dropped, no accounting.
 *
 * States: `Idle → Starting(s, job) → Live(s, job) → Idle`.
 */
internal class EngineSessionLifecycle(
    private val actions: Actions,
    mainDispatcher: CoroutineContext = Dispatchers.Main.immediate,
    mainScheduler: MainScheduler? = null,
    /** Wall source for `ran_ms`; injectable so plain (non-Robolectric) unit tests can run the Live transition. */
    private val clock: () -> Long = android.os.SystemClock::elapsedRealtime,
) {
    /** Main-confined side effects the owner invokes inside transitions; implemented by the service. */
    internal interface Actions {
        /**
         * Admission on Main, from Idle only: shutdown/gate checks, restart-budget decision
         * (the credit is spent here), and the launch of THE one start job — readiness on the
         * service scope, then [Event.BeginEngine] back to the owner. Returns that job, or null
         * when the start is not admitted (nothing has been opened; the owner only resets the
         * capture flag).
         */
        fun admitStart(session: Session): Job?

        /**
         * The native start, on Main, for a session whose readiness finished: shutdown/gate
         * rechecks, stream confirmation, engine start. Returns the engine job, or null when
         * refused or throwing — the attempt opened a stream and route, so the OWNER releases
         * them (ONE cleanup site).
         */
        fun beginEngine(session: Session, backend: Any): Job?

        /** The `Starting → Live` publication: stream hand-off, capture ON, clock, mode, cue, trace. */
        fun publishLive(session: Session)

        /** The owner's capture-flag publication (never the caller's). */
        fun publishCapture(running: Boolean)

        /** Starting but the gate no longer allows: stop the engine, release the stream. */
        fun stopEngineAndRelease()

        /** A start that ended before attaching: release the stream it does not own. */
        fun releaseRouting()

        /** `Live + Ended`: budget from attach-time `ranMs`, capture-stopped log, release, nudge. */
        fun onDeath(session: Session, ranMs: Long)

        /**
         * The LIVE stop's whole effect, decided by the owner's table: stop the engine, release
         * the route, log the reason and trace, then capture off and mode Off.
         */
        fun applyLiveStop(reason: StopReason)

        fun isGateAllowed(): Boolean
    }

    /**
     * How the owner reaches the Main thread. The default reads the Android Main looper and hands
     * work to the injected Main dispatcher; tests inject both so they can hold and release
     * off-Main drains and drive the event order exactly.
     */
    internal class MainScheduler(
        val isOnMain: () -> Boolean,
        val runOnMain: (() -> Unit) -> Unit,
    )

    internal class Session(val id: Int, mode: ListeningMode) {
        /** The owner's current mode for this session; updated when a newer active mode posts. */
        var mode: ListeningMode = mode
            internal set

        var job: Job? = null
            internal set

        /** True once the job handed back by the native start replaced the readiness job. */
        var engineBegun: Boolean = false
            internal set

        /** The moment the native attach confirmed (the `Starting → Live` transition). */
        var attachedAtMs: Long = 0L
            internal set
    }

    internal enum class Phase { Idle, Starting, Live }

    /**
     * WHY capture stops. Data, not a closure: the eligibility log's reason string and
     * user-requested flag are caller-domain facts computed BEFORE posting; the OWNER decides the
     * effects, keyed on the phase it held. [logReasons] is null when the stop has
     * no active-capture log (an intentional teardown stop), and set for an eligibility stop or
     * the destroy path.
     */
    internal data class StopReason(
        val kind: Kind,
        val logReasons: String? = null,
        val logUserRequested: Boolean = false,
    ) {
        enum class Kind { Eligibility, Intentional, Shutdown }
    }

    private sealed interface Event {
        class StartRequested(val mode: ListeningMode) : Event

        /** The start job's readiness finished; the backend travels with the ticketed event. */
        class BeginEngine(val session: Session, val backend: Any) : Event
        class Attached(val session: Session) : Event
        class Ended(val session: Session) : Event

        class Stop(val reason: StopReason) : Event
    }

    // ACTOR STATE — written ONLY by drain() on the Main thread. liveOrStarting/currentSessionId
    // are @Volatile mirrors for off-Main readers.
    private var phase: Phase = Phase.Idle
    private var session: Session? = null

    /** Main-confined; only the inline Main drain and Main posters touch it. */
    private var draining = false

    /** Main-confined; set by [shutdown] on the onDestroy path. */
    private var shuttingDown = false

    @Volatile
    private var liveOrStarting = false

    /** Main-confined like the channel; read for the count above. */
    private val queuedEvents = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile
    private var currentSessionId = 0

    private val channel = kotlinx.coroutines.channels.Channel<Event>(kotlinx.coroutines.channels.Channel.UNLIMITED)
    private val drainScope = CoroutineScope(mainDispatcher + SupervisorJob())
    private val scheduler: MainScheduler = mainScheduler ?: MainScheduler(
        isOnMain = defaultIsOnMain,
        // Default: hand the drain to the injected Main dispatcher. (Plain unit tests inject
        // their own; there is no looper to post to.)
        runOnMain = { block -> drainScope.launch { block() } },
    )


    private fun post(event: Event): Boolean {
        // ONE admission boundary: after close, trySend fails and the caller settles false.
        val result = channel.trySend(event)
        if (result.isFailure) return false
        queuedEvents.incrementAndGet()
        if (scheduler.isOnMain()) {
            // A Main poster drains inline; a nested post inside a running drain is picked up by
            // its loop (tryReceive until empty), so there is no lost wakeup.
            drain()
        } else {
            // Off-Main: ALWAYS hand the drain to Main, never skip.
            scheduler.runOnMain { drain() }
        }
        return true
    }

    /** Main-only. A plain flag: the thread is Main by construction, so no atomics are needed. */
    private fun drain() {
        if (draining) return
        draining = true
        try {
            while (true) {
                val event = channel.tryReceive().getOrNull() ?: break
                queuedEvents.decrementAndGet()
                try {
                    process(event)
                } catch (t: Throwable) {
                    // A throwing action must not kill the consumer: transitions have already
                    // moved state (and settled their verdicts) before acting, so the next event
                    // is still processed and nothing is stranded.
                    Timber.e(t, "[VoicePipeline] lifecycle action failed")
                }
            }
        } finally {
            draining = false
        }
    }

    private fun process(event: Event) {
        when (event) {
            is Event.StartRequested -> {
                if (shuttingDown) return
                val current = session
                if (phase == Phase.Idle || current == null) {
                    // Admission: the ONLY place a session is created and a start job launched.
                    val next = Session(currentSessionId + 1, event.mode)
                    val job = try {
                        actions.admitStart(next)
                    } catch (t: Throwable) {
                        Timber.e(t, "[VoicePipeline] lifecycle admission failed")
                        null
                    }
                    if (job == null) {
                        // Not admitted — nothing was opened. Reset the capture flag only; the
                        // route stays as the last transition left it.
                        actions.publishCapture(false)
                        return
                    }
                    next.job = job
                    phase = Phase.Starting
                    session = next
                    liveOrStarting = true
                    currentSessionId = next.id
                } else {
                    // Already Starting or Live: the newer active mode wins at attach.
                    current.mode = event.mode
                }
            }

            is Event.BeginEngine -> {
                // TICKET: a cancelled readiness job's late result is ignored — the id matches
                // only while THIS session is still the owner's current one.
                val current = session
                if (phase != Phase.Starting || current !== event.session) return
                val job = try {
                    actions.beginEngine(current, event.backend)
                } catch (t: Throwable) {
                    // THE ONE CLEANUP SITE: the native start threw — the
                    // engine did not take the stream, so the owner releases what the attempt
                    // opened. No service-side release exists.
                    Timber.e(t, "[VoicePipeline] lifecycle engine start failed")
                    null
                }
                if (job == null) {
                    toIdle(current)
                    try {
                        actions.releaseRouting()
                    } catch (t: Throwable) {
                        Timber.e(t, "[VoicePipeline] lifecycle release failed after refused start")
                    }
                    actions.publishCapture(false)
                    return
                }
                current.job = job
                current.engineBegun = true
            }

            is Event.Attached -> {
                val current = session
                if (phase != Phase.Starting || current !== event.session) return
                if (!actions.isGateAllowed()) {
                    // State first: a throwing stop can never leave the session Starting.
                    toIdle(current)
                    actions.stopEngineAndRelease()
                    actions.publishCapture(false)
                    return
                }
                current.attachedAtMs = clock()
                phase = Phase.Live
                actions.publishLive(current)
            }

            is Event.Ended -> {
                val current = session
                if (current !== event.session) return // stale callback
                when (phase) {
                    // Died before the native attach: a failed start, no accounting.
                    Phase.Starting -> {
                        toIdle(current)
                        actions.releaseRouting()
                        actions.publishCapture(false)
                    }
                    // The death: ONE accounting site. ran_ms measures from attach time, so an
                    // attach-then-die loop counts as fast deaths and the budget withholds.
                    Phase.Live -> {
                        val ranMs = clock() - current.attachedAtMs
                        toIdle(current)
                        actions.onDeath(current, ranMs)
                    }
                    Phase.Idle -> Unit
                }
            }

            is Event.Stop -> applyStop(event.reason)
        }
    }

    private fun toIdle(ended: Session) {
        ended.job = null
        session = null
        phase = Phase.Idle
        liveOrStarting = false
    }

    /**
     * ONE TABLE, keyed on the phase the session was in:
     * - Idle: nothing.
     * - Starting: stop the engine job, then release the route (no active-capture log); the
     *   attempt holds an engine that must stop even though capture never went live.
     * - Live: the full stop — engine, route, reason log, trace, capture off, mode Off.
     * A refused or throwing start releases the acquisition stream and route, then capture off.
     */
    private fun applyStop(reason: StopReason) {
        val prior = phase
        val stopping = session
        // A STARTING session's job is the readiness job: cancelling it keeps a stopped
        // session's readiness from running concurrently with the successor's. Its late posts
        // also carry the session ticket, so a job that slips through before cancellation is
        // dropped by the ticket check. A LIVE session's job is the engine: the engine stops
        // through its own completion (the quiescence contract), never an external cancel.
        if (prior == Phase.Starting && stopping?.engineBegun != true) stopping?.job?.cancel()
        stopping?.let { toIdle(it) }
        when (prior) {
            Phase.Idle -> Unit
            Phase.Starting -> {
                actions.stopEngineAndRelease()
                actions.publishCapture(false)
            }
            Phase.Live -> actions.applyLiveStop(reason)
        }
    }

    /**
     * Posts `StartRequested(mode)`. Non-suspending: the owner launches the start itself; the
     * collector never runs one. While Starting or Live the post only updates the pending mode.
     */
    fun requestStart(mode: ListeningMode): Boolean = post(Event.StartRequested(mode))

    /** The start job posts this when readiness finished; the backend travels with the event. */
    fun postReady(session: Session, backend: Any) {
        post(Event.BeginEngine(session, backend))
    }

    /** Posted by the engine's native attach path, just before the attachment completes. */
    fun postAttached(session: Session) {
        post(Event.Attached(session))
    }

    /** The ONLY thing the engine job's completion handler does. */
    fun postEnded(session: Session) {
        post(Event.Ended(session))
    }

    /**
     * Posts a stop carrying ONLY the reason. Admission stays open — only
     * [shutdown] closes it.
     */
    fun stop(reason: StopReason): Boolean = post(Event.Stop(reason))

    /**
     * INLINE MAIN SHUTDOWN (onDestroy): send `Shutdown`, close the channel, drain. The closed
     * channel still yields what it holds, in order, with `Shutdown` last — a queued start
     * settles false without starting the engine. Later posts fail at trySend; nothing hangs.
     */
    fun shutdown() {
        shuttingDown = true
        channel.trySend(Event.Stop(shutdownReason))
        channel.close()
        drain()
    }

    /** Depth of the event queue: posted minus drained. Non-experimental mirror of the channel. */
    internal val queuedEventCount: Int get() = queuedEvents.get()

    /** Whether a session exists and is Starting or Live — the @Volatile mirror for off-Main readers. */
    val startedOrStarting: Boolean
        get() = liveOrStarting

    /** Whether the engine is running: exactly the `Live` phase. */
    val isStarted: Boolean
        get() = phase == Phase.Live

    /** The current session's id for trace owner fields; 0 when no session exists. */
    fun currentSessionId(): Int = currentSessionId

    /** Test visibility: the current session, so a test can fake the attach clock. */
    internal val currentSessionForTest: Session?
        get() = session

    private companion object {
        private const val REASON_USER_STOP = "user_stop"
        private val shutdownReason = StopReason(StopReason.Kind.Shutdown, REASON_USER_STOP, true)
        private val defaultIsOnMain: () -> Boolean = {
            try {
                android.os.Looper.myLooper() === android.os.Looper.getMainLooper()
            } catch (t: Throwable) {
                false // plain unit tests have no looper; they inject their own scheduler
            }
        }
    }
}
