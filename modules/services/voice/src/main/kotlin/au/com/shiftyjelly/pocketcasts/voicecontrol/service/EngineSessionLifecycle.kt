package au.com.shiftyjelly.pocketcasts.voicecontrol.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import timber.log.Timber

/**
 * ONE OWNER of the engine session lifecycle, ON MAIN. The queue is a `Channel(UNLIMITED)`;
 * admission is a single `trySend` — failure (channel closed) returns false, so admission and
 * close share one boundary and there is NO closed flag and no cross-thread drain flag.
 *
 * The drain runs INLINE on Main (guru, round 6): a Main poster calls [drain] directly, an
 * off-Main poster always hands [drain] to the Main hook and never skips — so there is no lost
 * wakeup and no consumer coroutine whose stop could land after teardown has moved on. The
 * service's stop paths can assume a stop is applied when the posting call returns.
 *
 * The owner STARTS the engine: the caller does the suspending readiness wait, posts
 * `StartRequested` (via [start]) and awaits the Boolean outcome — used only for its failure
 * log. THE CALLER WRITES NOTHING: publication (capture flag, start clock, mode, cue,
 * notification, trace) happens only inside the owner's transitions, and cleanup (capture off,
 * release) happens in the owner's Idle transitions — a caller that resumes on a stale verdict
 * cannot overwrite a queued death.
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
        /** Gate + route + confirm + engine start. Returns the engine job, or null when refused. */
        fun startEngine(session: Session): Job?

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

    internal class Session(val id: Int) {
        var job: Job? = null
            internal set

        /** The moment the native attach confirmed (the `Starting → Live` transition). */
        var attachedAtMs: Long = 0L
            internal set
    }

    internal enum class Phase { Idle, Starting, Live }

    /**
     * WHY capture stops. Data, not a closure: the eligibility log's reason string and
     * user-requested flag are caller-domain facts computed BEFORE posting; the OWNER decides the
     * effects, keyed on the phase it held (spec round 8). [logReasons] is null when the stop has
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
        class StartRequested(val result: CompletableDeferred<Boolean>) : Event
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

    /** The outstanding start's verdict; completed by whichever transition resolves the attempt. */
    private var activeStart: CompletableDeferred<Boolean>? = null

    private fun post(event: Event): Boolean {
        // ONE admission boundary: after close, trySend fails and the caller settles false.
        val result = channel.trySend(event)
        if (result.isFailure) return false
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
                if (shuttingDown || phase != Phase.Idle || session != null) {
                    event.result.complete(false)
                    return
                }
                activeStart = event.result
                val next = Session(currentSessionId + 1)
                // A throwing startEngine settles the verdict false and leaves the state Idle;
                // the generic drain catch keeps the queue alive.
                val job = try {
                    actions.startEngine(next)
                } catch (t: Throwable) {
                    Timber.e(t, "[VoicePipeline] lifecycle start action failed")
                    null
                }
                if (job == null) {
                    // ONE cleanup path for refusal and throw (review round 9): the verdict
                    // settles FIRST — even a throwing release must leave it settled — then the
                    // attempt's opened stream and route are released exactly once, then capture
                    // off. The caller writes nothing.
                    settleStart(false)
                    try {
                        actions.releaseRouting()
                    } catch (t: Throwable) {
                        Timber.e(t, "[VoicePipeline] lifecycle release failed after refused start")
                    }
                    actions.publishCapture(false)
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
                    // State first: a throwing stop can never leave the session Starting.
                    toIdle(current)
                    settleStart(false)
                    actions.stopEngineAndRelease()
                    actions.publishCapture(false)
                    return
                }
                current.attachedAtMs = clock()
                phase = Phase.Live
                // STATE AND VERDICT BEFORE THE PUBLICATION EFFECTS: a caller that resumes on this
                // verdict sees the committed state, and a throwing publication cannot strand it.
                settleStart(true)
                actions.publishLive(current)
            }

            is Event.Ended -> {
                val current = session
                if (current !== event.session) return // stale callback
                when (phase) {
                    // Died before the native attach: a failed start, no accounting.
                    Phase.Starting -> {
                        toIdle(current)
                        settleStart(false)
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
     * ONE TABLE (spec round 8), keyed on the phase the session was in:
     * - Idle: nothing.
     * - Starting: stop the engine job, then release the route (no active-capture log); the
     *   attempt holds an engine that must stop even though capture never went live.
     * - Live: the full stop — engine, route, reason log, trace, capture off, mode Off.
     * A refused or throwing start releases the acquisition stream and route, then capture off.
     */
    private fun applyStop(reason: StopReason) {
        val prior = phase
        session?.let { toIdle(it) }
        settleStart(false)
        when (prior) {
            Phase.Idle -> Unit
            Phase.Starting -> {
                actions.stopEngineAndRelease()
                actions.publishCapture(false)
            }
            Phase.Live -> actions.applyLiveStop(reason)
        }
    }

    private fun settleStart(accepted: Boolean) {
        activeStart?.complete(accepted)
        activeStart = null
    }

    /**
     * Posts `StartRequested` and awaits the owner's verdict. Used only for the caller's failure
     * log — the caller publishes and cleans up NOTHING (the owner does, in its transitions).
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

    /**
     * Posts a stop carrying ONLY the reason (spec round 8). Admission stays open — only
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
