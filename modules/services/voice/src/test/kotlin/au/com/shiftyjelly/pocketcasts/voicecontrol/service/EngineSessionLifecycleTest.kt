package au.com.shiftyjelly.pocketcasts.voicecontrol.service

import au.com.shiftyjelly.pocketcasts.voicecontrol.mode.ListeningMode
import au.com.shiftyjelly.pocketcasts.voicecontrol.service.EngineSessionLifecycle.Phase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * ONE PLAIN SEQUENTIAL TEST PER TABLE ROW: each test drives the transition directly with the
 * owner's own lane (inline Main scheduler), no scheduling, no reflection, no waits. The channel
 * is the queue; admission is a single trySend; the drain runs inline on the injected Main.
 *
 * The owner launches starts (nothing else does): a post from Idle admits; a post while Starting
 * or Live updates the pending mode. The start job posts `postReady`; the native start decision
 * and every cleanup live in the owner's transitions.
 */
class EngineSessionLifecycleTest {

    /** Stand-in for the readied backend: the lifecycle treats it as opaque. */
    private val testBackend = Any()

    /** Inline Main scheduler for plain sequential rows. */
    private fun inlineScheduler() = EngineSessionLifecycle.MainScheduler(
        isOnMain = { true },
        runOnMain = { block -> block() },
    )

    /** Recording Actions; the drain runs inline on the test thread (injected inline Main). */
    private class Owner(var scheduler: EngineSessionLifecycle.MainScheduler? = null) {
        val startedEngines = mutableListOf<EngineSessionLifecycle.Session>()
        val beginBackends = mutableListOf<Any>()
        val published = mutableListOf<EngineSessionLifecycle.Session>()
        val captureFlags = mutableListOf<Boolean>()
        val stopEngineAndReleaseCalls = AtomicInteger(0)
        val releaseCalls = AtomicInteger(0)
        val deaths = mutableListOf<Pair<EngineSessionLifecycle.Session, Long>>()
        val liveStops = mutableListOf<EngineSessionLifecycle.StopReason>()
        val engineStops = AtomicInteger(0)

        @Volatile
        var gateAllowed: Boolean = true

        @Volatile
        var refuseAdmission: Boolean = false

        @Volatile
        var throwOnAdmit: Boolean = false

        @Volatile
        var refuseBegin: Boolean = false

        @Volatile
        var throwOnBegin: Boolean = false

        @Volatile
        var throwInLiveStop: Boolean = false

        @Volatile
        var throwOnRelease: Boolean = false

        val lifecycle = EngineSessionLifecycle(
            actions = object : EngineSessionLifecycle.Actions {
                override fun admitStart(session: EngineSessionLifecycle.Session): Job? {
                    if (throwOnAdmit) throw IllegalStateException("admission blew up")
                    if (refuseAdmission) return null
                    return Job()
                }

                override fun beginEngine(session: EngineSessionLifecycle.Session, backend: Any): Job? {
                    if (throwOnBegin) throw IllegalStateException("engine start blew up")
                    if (refuseBegin) return null
                    startedEngines += session
                    beginBackends += backend
                    return Job()
                }

                override fun publishLive(session: EngineSessionLifecycle.Session) {
                    published += session
                    captureFlags += true
                }

                override fun publishCapture(running: Boolean) {
                    captureFlags += running
                }

                override fun stopEngineAndRelease() {
                    engineStops.incrementAndGet()
                    stopEngineAndReleaseCalls.incrementAndGet()
                }

                override fun releaseRouting() {
                    releaseCalls.incrementAndGet()
                    if (throwOnRelease) throw IllegalStateException("release blew up")
                }

                override fun onDeath(session: EngineSessionLifecycle.Session, ranMs: Long) {
                    deaths += session to ranMs
                }

                override fun applyLiveStop(reason: EngineSessionLifecycle.StopReason) {
                    if (throwInLiveStop) throw IllegalStateException("live stop blew up")
                    liveStops += reason
                }

                override fun isGateAllowed(): Boolean = gateAllowed
            },
            mainDispatcher = Dispatchers.Unconfined,
            clock = { 0L },
            mainScheduler = scheduler ?: EngineSessionLifecycle.MainScheduler(
                isOnMain = { true },
                runOnMain = { block -> block() },
            ),
        )

        /** A stop carrying only the reason; the owner's table decides the effects. */
        fun stopRecording(): Boolean = lifecycle.stop(
            EngineSessionLifecycle.StopReason(EngineSessionLifecycle.StopReason.Kind.Intentional),
        )
    }

    @Test
    fun `stop cancels the Starting readiness job - a late readiness from the stopped session is dropped`() = runBlocking {
        val owner = Owner()
        owner.lifecycle.requestStart(ListeningMode.WakeWord)
        val stopped = owner.lifecycle.currentSessionForTest!!
        val readinessJob = stopped.job!!
        assertTrue(readinessJob.isActive)

        // STOP while readiness is in flight: the owner owns the job and cancels it, so the
        // stopped session's readiness cannot run concurrently with the successor's.
        assertTrue(owner.stopRecording())
        assertTrue("the readiness job was cancelled by the stop", !readinessJob.isActive)
        assertEquals(1, owner.stopEngineAndReleaseCalls.get())

        // A new start is admitted; the OLD readiness returning late must be dropped whole —
        // the backend travels with the ticketed event, so backend A cannot leak into the
        // successor's native start.
        assertTrue(owner.lifecycle.requestStart(ListeningMode.Continuous))
        val current = owner.lifecycle.currentSessionForTest!!
        val backendA = Any()
        val backendB = Any()
        owner.lifecycle.postReady(stopped, backendA)
        assertEquals("the stale ticket is dropped", 0, owner.startedEngines.size)
        owner.lifecycle.postReady(current, backendB)
        assertEquals(1, owner.startedEngines.size)
        assertEquals(current, owner.startedEngines.single())
        assertEquals("the successor's native start uses its own backend", backendB, owner.beginBackends.single())
    }

    @Test
    fun `row start admitted - capture goes live only at the Attached transition`() = runBlocking {
        val owner = Owner()
        assertTrue(owner.lifecycle.requestStart(ListeningMode.WakeWord))
        // Admitted: Starting, engine not begun until the readiness posts back.
        assertEquals(Phase.Starting, owner.phase())
        assertEquals(0, owner.startedEngines.size)
        assertEquals(0, owner.captureFlags.size)

        // Readiness done: the native start decision runs on Main.
        val session = owner.lifecycle.currentSessionForTest!!
        owner.lifecycle.postReady(session, testBackend)
        assertEquals(1, owner.startedEngines.size)

        // Capture ON and the publication happen only at the Attached transition.
        owner.lifecycle.postAttached(session)
        assertEquals(Phase.Live, owner.phase())
        assertEquals(listOf(true), owner.captureFlags)
        assertEquals(listOf(session), owner.published)
    }

    @Test
    fun `row post while live - no new admission, the pending mode updates`() = runBlocking {
        val owner = Owner()
        owner.lifecycle.requestStart(ListeningMode.WakeWord)
        val session = owner.lifecycle.currentSessionForTest!!
        owner.lifecycle.postReady(session, testBackend)
        owner.lifecycle.postAttached(session)

        assertTrue(owner.lifecycle.requestStart(ListeningMode.Continuous))
        assertEquals(1, owner.startedEngines.size)
        assertEquals(1, owner.published.size)
        assertEquals("the owner's current mode wins", ListeningMode.Continuous, session.mode)
    }

    @Test
    fun `row admission refused - stays Idle, capture off, nothing opened`() = runBlocking {
        val owner = Owner()
        owner.refuseAdmission = true
        assertTrue(owner.lifecycle.requestStart(ListeningMode.WakeWord))
        assertEquals(Phase.Idle, owner.phase())
        assertEquals(0, owner.startedEngines.size)
        assertEquals(listOf(false), owner.captureFlags)
        assertEquals("nothing was opened, so nothing is released", 0, owner.releaseCalls.get())
    }

    @Test
    fun `row throwing admission - state Idle, queue alive`() = runBlocking {
        val owner = Owner()
        owner.throwOnAdmit = true
        assertTrue(owner.lifecycle.requestStart(ListeningMode.WakeWord))
        assertEquals(Phase.Idle, owner.phase())

        // The generic drain catch keeps the queue alive: a later post is still processed.
        owner.throwOnAdmit = false
        owner.refuseAdmission = true
        assertTrue(owner.lifecycle.requestStart(ListeningMode.WakeWord))
        assertEquals(listOf(false, false), owner.captureFlags)
    }

    @Test
    fun `row native start refused - the owner releases once, state Idle`() = runBlocking {
        val owner = Owner()
        owner.lifecycle.requestStart(ListeningMode.WakeWord)
        val session = owner.lifecycle.currentSessionForTest!!
        owner.refuseBegin = true
        owner.lifecycle.postReady(session, testBackend)
        assertEquals(Phase.Idle, owner.phase())
        assertEquals("the attempt opened a stream: exactly one release", 1, owner.releaseCalls.get())
        assertEquals(listOf(false), owner.captureFlags)
    }

    @Test
    fun `row native start throwing - one release even when the release throws, queue alive`() = runBlocking {
        val owner = Owner()
        owner.lifecycle.requestStart(ListeningMode.WakeWord)
        val session = owner.lifecycle.currentSessionForTest!!
        owner.throwOnBegin = true
        owner.throwOnRelease = true
        owner.lifecycle.postReady(session, testBackend)
        assertEquals("exactly one release attempt", 1, owner.releaseCalls.get())
        assertEquals(Phase.Idle, owner.phase())
        assertEquals(listOf(false), owner.captureFlags)

        // The queue is alive after the throwing cleanup.
        owner.throwOnBegin = false
        owner.throwOnRelease = false
        assertTrue(owner.lifecycle.requestStart(ListeningMode.WakeWord))
        assertEquals(Phase.Starting, owner.phase())
    }

    @Test
    fun `row Attached with the gate lost - engine stopped, routing released, no publication`() = runBlocking {
        val owner = Owner()
        owner.lifecycle.requestStart(ListeningMode.WakeWord)
        val session = owner.lifecycle.currentSessionForTest!!
        owner.lifecycle.postReady(session, testBackend)
        owner.gateAllowed = false
        owner.lifecycle.postAttached(session)
        assertEquals(Phase.Idle, owner.phase())
        assertEquals(0, owner.published.size)
        assertEquals(1, owner.stopEngineAndReleaseCalls.get())
        assertEquals(listOf(false), owner.captureFlags)
    }

    @Test
    fun `row Ended while Starting - failed start, release, no accounting`() = runBlocking {
        val owner = Owner()
        owner.lifecycle.requestStart(ListeningMode.WakeWord)
        val session = owner.lifecycle.currentSessionForTest!!
        owner.lifecycle.postReady(session, testBackend)
        owner.lifecycle.postEnded(session)
        assertEquals(Phase.Idle, owner.phase())
        assertEquals(1, owner.releaseCalls.get())
        assertEquals(0, owner.deaths.size)
        assertEquals(listOf(false), owner.captureFlags)
    }

    @Test
    fun `row Ended while Live - ONE death, ran_ms measured from attach`() = runBlocking {
        val owner = Owner()
        owner.lifecycle.requestStart(ListeningMode.WakeWord)
        val session = owner.lifecycle.currentSessionForTest!!
        owner.lifecycle.postReady(session, testBackend)
        owner.lifecycle.postAttached(session)
        owner.lifecycle.postEnded(session)
        assertEquals(Phase.Idle, owner.phase())
        assertEquals(1, owner.deaths.size)
        assertEquals(0L, owner.deaths[0].second)
    }

    @Test
    fun `row Stop while Live - the table applies the full live stop`() = runBlocking {
        val owner = Owner()
        owner.lifecycle.requestStart(ListeningMode.WakeWord)
        val session = owner.lifecycle.currentSessionForTest!!
        owner.lifecycle.postReady(session, testBackend)
        owner.lifecycle.postAttached(session)
        assertTrue(owner.stopRecording())
        assertEquals(Phase.Idle, owner.phase())
        assertEquals(1, owner.liveStops.size)
        assertEquals(0, owner.deaths.size)
    }

    @Test
    fun `row Stop while Starting - the session is left, the engine row stops and releases`() = runBlocking {
        val owner = Owner()
        owner.lifecycle.requestStart(ListeningMode.WakeWord)
        val session = owner.lifecycle.currentSessionForTest!!
        // The readiness job is NOT cancelled (an external kill reads as an abandoned
        // cancellation at teardown); its late posts are dropped by the ticket instead.
        assertTrue(owner.stopRecording())
        assertEquals(Phase.Idle, owner.phase())
        owner.lifecycle.postReady(session, testBackend)
        assertEquals("the late ready post is dropped", 0, owner.startedEngines.size)
        assertEquals(1, owner.stopEngineAndReleaseCalls.get())
        assertEquals(0, owner.liveStops.size)
    }

    @Test
    fun `row Stop while Idle - the table does nothing`() {
        val owner = Owner()
        assertTrue(owner.stopRecording())
        assertEquals(0, owner.engineStops.get())
        assertEquals(0, owner.releaseCalls.get())
    }

    @Test
    fun `row Shutdown - stop applies, a queued start is dropped, admission closes`() = runBlocking {
        val owner = Owner()
        owner.lifecycle.requestStart(ListeningMode.WakeWord)
        val session = owner.lifecycle.currentSessionForTest!!
        owner.lifecycle.postReady(session, testBackend)
        owner.lifecycle.postAttached(session)
        owner.lifecycle.shutdown()
        assertEquals(Phase.Idle, owner.phase())
        // After close, trySend fails: the post is refused, not silently queued.
        assertFalse(owner.lifecycle.requestStart(ListeningMode.WakeWord))
    }

    @Test
    fun `a start queued with its drain held until shutdown is dropped and never starts`() = runBlocking {
        val pending = mutableListOf<() -> Unit>()
        val held = EngineSessionLifecycle.MainScheduler(
            isOnMain = { false },
            runOnMain = { block -> pending += block },
        )
        val owner = Owner(held)
        // Off-Main post: admitted into the channel, the drain is HELD.
        assertTrue(owner.lifecycle.requestStart(ListeningMode.WakeWord))
        assertEquals(0, owner.startedEngines.size)
        assertEquals(1, pending.size)

        // Shutdown posts its stop, closes, and drains on the calling thread.
        owner.lifecycle.shutdown()
        // The queued start is dropped by the shuttingDown guard: no engine, no admission.
        assertEquals(0, owner.startedEngines.size)
        assertEquals(Phase.Idle, owner.phase())

        // Releasing the held block afterwards is a no-op: the drain already ran inline.
        val blocks = pending.toList()
        pending.clear()
        blocks.forEach { it() }
        assertEquals(0, owner.startedEngines.size)
    }

    @Test
    fun `a late ready post from a cancelled session is dropped by the ticket`() = runBlocking {
        val owner = Owner()
        owner.lifecycle.requestStart(ListeningMode.WakeWord)
        val session = owner.lifecycle.currentSessionForTest!!
        owner.lifecycle.postReady(session, testBackend)
        owner.lifecycle.postAttached(session)
        owner.lifecycle.postEnded(session)

        // The readiness job completed after its session was left: same ticket, owner is Idle.
        owner.lifecycle.postReady(session, testBackend)
        assertEquals("no new admission, no native start", 1, owner.startedEngines.size)
        assertEquals(Phase.Idle, owner.phase())
    }

    @Test
    fun `row event for another session is a no-op`() = runBlocking {
        val owner = Owner()
        owner.lifecycle.requestStart(ListeningMode.WakeWord)
        val session = owner.lifecycle.currentSessionForTest!!
        owner.lifecycle.postReady(session, testBackend)
        val stale = EngineSessionLifecycle.Session(99, ListeningMode.Continuous)
        owner.lifecycle.postAttached(stale)
        owner.lifecycle.postEnded(stale)
        assertEquals(0, owner.published.size)
        assertEquals(0, owner.deaths.size)
        assertEquals(Phase.Starting, owner.phase())
        owner.lifecycle.postAttached(session)
        assertEquals(Phase.Live, owner.phase())
    }

    @Test
    fun `attach then die at once - both callbacks settle before ONE drain returns`() = runBlocking {
        val pending = mutableListOf<() -> Unit>()
        val held = EngineSessionLifecycle.MainScheduler(
            isOnMain = { false },
            runOnMain = { block -> pending += block },
        )
        val owner = Owner(held)
        owner.lifecycle.requestStart(ListeningMode.WakeWord)

        // Drain 1 admits the start (Starting).
        pending.removeAt(0).invoke()
        val session = owner.lifecycle.currentSessionForTest!!
        owner.lifecycle.postReady(session, testBackend)

        // Both callbacks posted while the drain is held.
        owner.lifecycle.postAttached(session)
        owner.lifecycle.postEnded(session)

        // Drain: each released block empties the queue to the end, so the two callbacks settle
        // before the FIRST released drain finishes — one publication, one death, nothing left.
        while (pending.isNotEmpty()) pending.removeAt(0).invoke()
        assertEquals(listOf(true), owner.captureFlags)
        assertEquals(1, owner.deaths.size)
        assertEquals(0L, owner.deaths[0].second)
        assertEquals(Phase.Idle, owner.phase())
        assertEquals(0, pending.size)
    }

    @Test
    fun `a throwing live-stop action still leaves the session Idle and the queue alive`() = runBlocking {
        val owner = Owner()
        owner.lifecycle.requestStart(ListeningMode.WakeWord)
        val session = owner.lifecycle.currentSessionForTest!!
        owner.lifecycle.postReady(session, testBackend)
        owner.lifecycle.postAttached(session)
        owner.throwInLiveStop = true
        assertTrue(owner.stopRecording())
        assertEquals("state moved before the throwing effect", Phase.Idle, owner.phase())

        // The queue survived the throw: a fresh start is admitted and processed.
        owner.throwInLiveStop = false
        assertTrue(owner.lifecycle.requestStart(ListeningMode.WakeWord))
        assertEquals(Phase.Starting, owner.phase())
    }

    @Test
    fun `off-Main post schedules exactly one drain - no lost wakeup at drain exit`() = runBlocking {
        val pending = mutableListOf<() -> Unit>()
        val held = EngineSessionLifecycle.MainScheduler(
            isOnMain = { false },
            runOnMain = { block -> pending += block },
        )
        val owner = Owner(held)
        owner.lifecycle.requestStart(ListeningMode.WakeWord)
        assertEquals(1, pending.size)
        pending.removeAt(0).invoke()
        val session = owner.lifecycle.currentSessionForTest!!
        owner.lifecycle.postReady(session, testBackend)
        assertEquals(1, pending.size)
        pending.removeAt(0).invoke()
        assertEquals(1, owner.startedEngines.size)
    }

    private fun Owner.phase(): Phase =
        when {
            lifecycle.isStarted -> Phase.Live
            lifecycle.startedOrStarting -> Phase.Starting
            else -> Phase.Idle
        }
}
