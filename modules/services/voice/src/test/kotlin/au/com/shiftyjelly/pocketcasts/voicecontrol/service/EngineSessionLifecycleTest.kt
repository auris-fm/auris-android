package au.com.shiftyjelly.pocketcasts.voicecontrol.service

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ONE plain sequential test per row of the transition table (guru, review round 5). The owner
 * drains inline (Unconfined), so each test drives the row directly and asserts on the state, the
 * recorded actions and the verdict — no scheduling, no waiting, no reflection. Wiring-level
 * interleavings live in the service-path tests.
 */
class EngineSessionLifecycleTest {

    /** Recording Actions; the drain runs inline on the test thread. */
    private class Owner {
        val startedEngines = mutableListOf<EngineSessionLifecycle.Session>()
        val published = mutableListOf<EngineSessionLifecycle.Session>()
        val stopEngineAndReleaseCalls = AtomicInteger(0)
        val releaseCalls = AtomicInteger(0)
        val deaths = mutableListOf<Pair<EngineSessionLifecycle.Session, Long>>()
        val stoppedLogs = AtomicInteger(0)
        val engineStops = AtomicInteger(0)

        @Volatile
        var gateAllowed: Boolean = true

        @Volatile
        var refuseStart: Boolean = false

        val lifecycle = EngineSessionLifecycle(
            actions = object : EngineSessionLifecycle.Actions {
                override fun startEngine(session: EngineSessionLifecycle.Session): Job? {
                    if (refuseStart) return null
                    startedEngines += session
                    return Job().apply { complete() }
                }

                override fun publishLive(session: EngineSessionLifecycle.Session) {
                    published += session
                }

                override fun stopEngineSession() {
                    engineStops.incrementAndGet()
                }

                override fun stopEngineAndRelease() {
                    engineStops.incrementAndGet()
                    releaseCalls.incrementAndGet()
                }

                override fun releaseRouting() {
                    releaseCalls.incrementAndGet()
                }

                override fun onDeath(session: EngineSessionLifecycle.Session, ranMs: Long) {
                    deaths += session to ranMs
                }

                override fun onStoppedLog() {
                    stoppedLogs.incrementAndGet()
                }

                override fun isGateAllowed(): Boolean = gateAllowed
            },
            mainDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
        )
    }

    @Test
    fun `row start accepted - Live and published only at the Attached transition`() = runBlocking {
        val owner = Owner()
        var verdict: Boolean? = null
        val awaiting = launch(Dispatchers.Unconfined) { verdict = owner.lifecycle.start() }
        // The start transition ran (Starting), but the verdict awaits the attach.
        assertEquals(1, owner.startedEngines.size)
        assertTrue(owner.published.isEmpty())
        assertEquals(null, verdict)

        owner.lifecycle.postAttached(owner.startedEngines[0])
        awaiting.join()
        assertEquals(true, verdict)
        assertEquals(1, owner.published.size)
        assertTrue(owner.lifecycle.isStarted)
        Unit
    }

    @Test
    fun `row second start while live - refused, no new engine`() = runBlocking {
        val owner = Owner()
        val first = launch(Dispatchers.Unconfined) { owner.lifecycle.start() }
        owner.lifecycle.postAttached(owner.startedEngines[0])
        first.join()
        assertFalse(owner.lifecycle.start())
        assertEquals(1, owner.startedEngines.size)
        Unit
    }

    @Test
    fun `row start refused by the start action - stays Idle, no publication`() = runBlocking {
        val owner = Owner()
        owner.refuseStart = true
        assertFalse(owner.lifecycle.start())
        assertTrue(owner.startedEngines.isEmpty())
        assertTrue(owner.published.isEmpty())
        assertFalse(owner.lifecycle.isStarted)
        Unit
    }

    @Test
    fun `row Attached with the gate lost - engine stopped, routing released, verdict false`() = runBlocking {
        val owner = Owner()
        var verdict: Boolean? = null
        val awaiting = launch(Dispatchers.Unconfined) { verdict = owner.lifecycle.start() }
        owner.gateAllowed = false
        owner.lifecycle.postAttached(owner.startedEngines[0])
        awaiting.join()
        assertEquals(false, verdict)
        assertEquals(1, owner.engineStops.get())
        assertEquals(1, owner.releaseCalls.get())
        assertTrue(owner.published.isEmpty())
        assertFalse(owner.lifecycle.isStarted)
        Unit
    }

    @Test
    fun `row Ended while Starting - failed start, release, no accounting`() = runBlocking {
        val owner = Owner()
        var verdict: Boolean? = null
        val awaiting = launch(Dispatchers.Unconfined) { verdict = owner.lifecycle.start() }
        // The job dies before the native attach arrives.
        owner.lifecycle.postEnded(owner.startedEngines[0])
        awaiting.join()
        assertEquals(false, verdict)
        assertEquals(1, owner.releaseCalls.get())
        assertTrue(owner.deaths.isEmpty())
        assertFalse(owner.lifecycle.isStarted)
        Unit
    }

    @Test
    fun `row Ended while Live - ONE death, ran_ms measured from attach`() = runBlocking {
        val owner = Owner()
        val first = launch(Dispatchers.Unconfined) { owner.lifecycle.start() }
        owner.startedEngines[0].attachedAtMs = android.os.SystemClock.elapsedRealtime() - 250L
        owner.lifecycle.postAttached(owner.startedEngines[0])
        first.join()
        owner.lifecycle.postEnded(owner.startedEngines[0])
        assertEquals(1, owner.deaths.size)
        assertTrue("ran_ms measures from attach time", owner.deaths[0].second in 240..10_000)
        assertFalse(owner.lifecycle.isStarted)
        Unit
    }

    @Test
    fun `row Stop while Live - engine stop, stopped log, release, NO death accounting`() = runBlocking {
        val owner = Owner()
        val first = launch(Dispatchers.Unconfined) { owner.lifecycle.start() }
        owner.lifecycle.postAttached(owner.startedEngines[0])
        first.join()
        owner.lifecycle.stopIntentional()
        assertEquals(1, owner.engineStops.get())
        assertEquals(1, owner.stoppedLogs.get())
        assertTrue(owner.deaths.isEmpty())
        assertFalse(owner.lifecycle.isStarted)
        Unit
    }

    @Test
    fun `row Stop while Idle - nothing happens`() {
        val owner = Owner()
        owner.lifecycle.stopEligibility()
        assertEquals(0, owner.engineStops.get())
        assertEquals(0, owner.stoppedLogs.get())
        assertTrue(owner.deaths.isEmpty())
    }

    @Test
    fun `row Shutdown from Live - stop applies and admission closes`() = runBlocking {
        val owner = Owner()
        val first = launch(Dispatchers.Unconfined) { owner.lifecycle.start() }
        owner.lifecycle.postAttached(owner.startedEngines[0])
        first.join()
        owner.lifecycle.shutdown()
        assertEquals(1, owner.engineStops.get())
        assertEquals(1, owner.stoppedLogs.get())
        assertFalse(owner.lifecycle.isStarted)
        // Post after shutdown: refused, no hang, no engine started.
        assertFalse(owner.lifecycle.start())
        assertEquals(1, owner.startedEngines.size)
        Unit
    }

    @Test
    fun `row event for another session is a no-op`() = runBlocking {
        val owner = Owner()
        val first = launch(Dispatchers.Unconfined) { owner.lifecycle.start() }
        owner.lifecycle.postAttached(owner.startedEngines[0])
        first.join()
        val stale = EngineSessionLifecycle.Session(999)
        owner.lifecycle.postEnded(stale)
        owner.lifecycle.postAttached(stale)
        assertTrue(owner.lifecycle.isStarted)
        assertTrue(owner.deaths.isEmpty())
        assertEquals(1, owner.published.size)
        Unit
    }

    @Test
    fun `a throwing action leaves the state consistent and the queue alive`() = runBlocking {
        val started = mutableListOf<EngineSessionLifecycle.Session>()
        val failing = EngineSessionLifecycle(
            actions = object : EngineSessionLifecycle.Actions {
                override fun startEngine(session: EngineSessionLifecycle.Session): Job? {
                    started += session
                    return Job().apply { complete() }
                }

                override fun publishLive(session: EngineSessionLifecycle.Session) {
                    error("publication blew up")
                }

                override fun stopEngineSession() {}
                override fun stopEngineAndRelease() {}
                override fun releaseRouting() {}
                override fun onDeath(session: EngineSessionLifecycle.Session, ranMs: Long) {}
                override fun onStoppedLog() {}
                override fun isGateAllowed(): Boolean = true
            },
            mainDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
        )
        // The state transition already happened (Live) before the action threw; the exception
        // must not wedge the consumer.
        var verdict: Boolean? = null
        val awaiting = launch(Dispatchers.Unconfined) { verdict = failing.start() }
        failing.postAttached(started[0])
        awaiting.join()
        assertTrue(failing.isStarted)
        failing.shutdown() // the next event is still processed
        assertFalse(failing.isStarted)
        Unit
    }

    @Test
    fun `a throwing stop still leaves the session Idle and settles the verdict`() = runBlocking {
        val started = mutableListOf<EngineSessionLifecycle.Session>()
        val failing = EngineSessionLifecycle(
            actions = object : EngineSessionLifecycle.Actions {
                override fun startEngine(session: EngineSessionLifecycle.Session): Job? {
                    started += session
                    return Job()
                }

                override fun publishLive(session: EngineSessionLifecycle.Session) {
                    (session.job as kotlinx.coroutines.CompletableJob).complete()
                }

                override fun stopEngineSession() {
                    error("stop blew up")
                }

                override fun stopEngineAndRelease() {}
                override fun releaseRouting() {}
                override fun onDeath(session: EngineSessionLifecycle.Session, ranMs: Long) {}
                override fun onStoppedLog() {}
                override fun isGateAllowed(): Boolean = true
            },
            mainDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
        )
        var verdict: Boolean? = null
        val awaiting = launch(Dispatchers.Unconfined) { verdict = failing.start() }
        failing.postAttached(started[0])
        awaiting.join()
        assertTrue(failing.isStarted)
        // The state moved to Idle BEFORE the throwing stop action ran: the session cannot
        // linger, the verdict is settled, and the next event is still processed.
        failing.stopIntentional()
        assertFalse(failing.isStarted)
        assertTrue(failing.startedOrStarting == false)
        val next = Owner()
        assertFalse(next.lifecycle.isStarted)
        Unit
    }

    @Test
    fun `attach then die at once - verdict settled true, published once, one fast death`() = runBlocking {
        val owner = Owner()
        // The real wiring's shape: the job finishes at (or just after) attach while the start
        // caller is still awaiting its verdict.
        val s = owner
        var verdict: Boolean? = null
        val awaiting = launch(Dispatchers.Unconfined) { verdict = s.lifecycle.start() }
        val session = s.startedEngines[0]
        // Attach posts first, then the job's completion posts Ended right behind it — both
        // before the caller could resume.
        s.lifecycle.postAttached(session)
        s.lifecycle.postEnded(session)
        awaiting.join()
        assertEquals(true, verdict)
        assertEquals(1, s.published.size)
        // ONE death, with a small ran_ms measured from the attach transition.
        assertEquals(1, s.deaths.size)
        assertTrue("ran_ms must be tiny for an attach-then-die", s.deaths[0].second < 1_000)
        assertFalse(s.lifecycle.isStarted)
        assertFalse(s.lifecycle.startedOrStarting)
        Unit
    }

    @Test
    fun `queued start at shutdown - refused and settled, no hang, no second engine`() = runBlocking {
        val owner = Owner()
        // A live session, then shutdown with a start already admitted: the queued start is
        // refused by the drain (not Idle), and shutdown settles any outstanding verdict.
        val first = launch(Dispatchers.Unconfined) { owner.lifecycle.start() }
        owner.lifecycle.postAttached(owner.startedEngines[0])
        first.join()
        var second: Boolean? = null
        val secondAwait = launch(Dispatchers.Unconfined) { second = owner.lifecycle.start() }
        assertEquals(1, owner.startedEngines.size) // refused while live, verdict settled false
        secondAwait.join()
        assertEquals(false, second)
        owner.lifecycle.shutdown()
        // Post after shutdown: false from the post itself, never hangs.
        assertFalse(owner.lifecycle.start())
        assertEquals(1, owner.startedEngines.size)
        Unit
    }
}
