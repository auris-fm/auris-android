package au.com.shiftyjelly.pocketcasts.voicecontrol.service

import au.com.shiftyjelly.pocketcasts.voicecontrol.service.EngineSessionLifecycle.Phase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * ONE PLAIN SEQUENTIAL TEST PER TABLE ROW (guru round 5, spec-confirmed): each test drives the
 * transition directly with the owner's own lane (inline Main scheduler), no scheduling, no
 * reflection, no waits. The channel is the queue; admission is a single trySend; the drain runs
 * inline on the injected Main.
 */
class EngineSessionLifecycleTest {

    /** Inline Main scheduler for plain sequential rows. */
    private fun inlineScheduler() = EngineSessionLifecycle.MainScheduler(
        isOnMain = { true },
        runOnMain = { block -> block() },
    )



    /** Recording Actions; the drain runs inline on the test thread (injected inline Main). */
    private class Owner(var scheduler: EngineSessionLifecycle.MainScheduler? = null) {
        val startedEngines = mutableListOf<EngineSessionLifecycle.Session>()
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
        var refuseStart: Boolean = false

        @Volatile
        var throwOnStart: Boolean = false

        @Volatile
        var throwInLiveStop: Boolean = false

        @Volatile
        var throwOnRelease: Boolean = false

        val lifecycle = EngineSessionLifecycle(
            actions = object : EngineSessionLifecycle.Actions {
                override fun startEngine(session: EngineSessionLifecycle.Session): Job? {
                    if (throwOnStart) throw IllegalStateException("start blew up")
                    if (refuseStart) return null
                    startedEngines += session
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
        // The owner published capture OFF and released routing for the failed start (the
        // caller writes nothing).
        assertEquals(listOf(false), owner.captureFlags)
        assertEquals(1, owner.releaseCalls.get())
        Unit
    }

    @Test
    fun `row throwing start action - verdict settled false, state Idle, queue alive`() = runBlocking {
        val owner = Owner()
        owner.throwOnStart = true
        assertFalse(owner.lifecycle.start())
        // A thrown start releases the routing the attempt may have opened.
        assertEquals(1, owner.releaseCalls.get())
        // The SAME failing owner still processes a later event (not a fresh owner).
        owner.throwOnStart = false
        var verdict: Boolean? = null
        val awaiting = launch(Dispatchers.Unconfined) { verdict = owner.lifecycle.start() }
        owner.lifecycle.postAttached(owner.startedEngines[0])
        awaiting.join()
        assertEquals(true, verdict)
        Unit
    }

    @Test
    fun `row Attached with the gate lost - engine stopped, routing released, verdict false`() = runBlocking {
        val owner = Owner()
        val awaiting = launch(Dispatchers.Unconfined) { owner.lifecycle.start() }
        val session = owner.startedEngines[0]
        owner.gateAllowed = false
        owner.lifecycle.postAttached(session)
        awaiting.join()
        assertEquals(false, owner.lifecycle.isStarted)
        assertEquals(1, owner.stopEngineAndReleaseCalls.get())
        assertTrue(owner.published.isEmpty())
        // The owner published capture OFF for the refused attach.
        assertEquals(listOf(false), owner.captureFlags)
        Unit
    }

    @Test
    fun `row Ended while Starting - failed start, release, no accounting`() = runBlocking {
        val owner = Owner()
        var verdict: Boolean? = null
        val awaiting = launch(Dispatchers.Unconfined) { verdict = owner.lifecycle.start() }
        val session = owner.startedEngines[0]
        // THE EVENT ORDER THE REVIEWER ASKED FOR: Ended is queued BEFORE the caller resumes.
        owner.lifecycle.postEnded(session)
        awaiting.join()
        assertEquals(false, verdict)
        assertEquals(1, owner.releaseCalls.get())
        assertTrue(owner.deaths.isEmpty())
        assertEquals(listOf(false), owner.captureFlags)
        Unit
    }

    @Test
    fun `row Ended while Live - ONE death, ran_ms measured from attach`() = runBlocking {
        val owner = Owner()
        var verdict: Boolean? = null
        val awaiting = launch(Dispatchers.Unconfined) { verdict = owner.lifecycle.start() }
        val session = owner.startedEngines[0]
        owner.lifecycle.postAttached(session)
        awaiting.join()
        owner.lifecycle.postEnded(session)
        assertEquals(1, owner.deaths.size)
        assertTrue("ran_ms from attach must be small", owner.deaths[0].second < 1_000)
        // The accounting ran after the state cleared; capture OFF was published by the death path
        // (the onDeath action in the real service), the owner itself published capture ON at Live.
        assertEquals(listOf(true), owner.captureFlags)
        Unit
    }

    @Test
    fun `row Stop while Live - the table applies the full live stop`() = runBlocking {
        val owner = Owner()
        val first = launch(Dispatchers.Unconfined) { owner.lifecycle.start() }
        owner.lifecycle.postAttached(owner.startedEngines[0])
        first.join()
        assertTrue(owner.stopRecording())
        // The table's Live row ran the live-stop action with the carried reason.
        assertEquals(1, owner.liveStops.size)
        assertEquals(EngineSessionLifecycle.StopReason.Kind.Intentional, owner.liveStops[0].kind)
        assertFalse(owner.lifecycle.isStarted)
        assertTrue(owner.deaths.isEmpty())
        Unit
    }

    @Test
    fun `row Stop while Starting - the table stops the engine and releases, no live stop`() = runBlocking {
        val owner = Owner()
        val awaiting = launch(Dispatchers.Unconfined) { owner.lifecycle.start() }
        // Stop while the attempt is still Starting (no attach yet).
        assertTrue(owner.stopRecording())
        awaiting.join()
        // Starting row: the attempt holds an engine — stopped and released, no active-capture
        // log, and the caller's verdict settled false.
        assertEquals(1, owner.stopEngineAndReleaseCalls.get())
        assertTrue(owner.liveStops.isEmpty())
        assertTrue(owner.deaths.isEmpty())
        Unit
    }

    @Test
    fun `row Stop while Idle - the table does nothing`() {
        val owner = Owner()
        assertTrue(owner.stopRecording())
        assertTrue(owner.liveStops.isEmpty())
        assertEquals(0, owner.stopEngineAndReleaseCalls.get())
        Unit
    }

    @Test
    fun `row Shutdown - stop applies, queued start settles false, admission closes`() = runBlocking {
        val owner = Owner()
        val first = launch(Dispatchers.Unconfined) { owner.lifecycle.start() }
        owner.lifecycle.postAttached(owner.startedEngines[0])
        first.join()
        owner.lifecycle.shutdown()
        assertEquals(listOf(EngineSessionLifecycle.StopReason.Kind.Shutdown), owner.liveStops.map { it.kind })
        assertFalse(owner.lifecycle.isStarted)
        // Post after shutdown: refused from the trySend itself, no hang, no engine.
        assertFalse(owner.lifecycle.start())
        assertEquals(1, owner.startedEngines.size)
        Unit
    }

    @Test
    fun `a start queued with its drain held until shutdown settles false and never starts`() = runBlocking {
        val pending = mutableListOf<() -> Unit>()
        val owner = Owner(
            EngineSessionLifecycle.MainScheduler(
                isOnMain = { false },
                runOnMain = { block -> pending += block },
            ),
        )
        // The start is ADMITTED but its drain is still held: nothing has run.
        var verdict: Boolean? = null
        val awaiting = launch(Dispatchers.Unconfined) { verdict = owner.lifecycle.start() }
        assertEquals(null, verdict)
        assertTrue(owner.startedEngines.isEmpty())
        // Shutdown processes the queue in order: the queued start settles false WITHOUT
        // calling startEngine, then the stop applies.
        owner.lifecycle.shutdown()
        assertEquals(false, verdict)
        assertEquals("no engine may start for the queued start", 0, owner.startedEngines.size)
        // The shutdown stop itself applies through the table (Idle row: no live-stop action).
        awaiting.join()
        // Releasing the drain the poster handed to Main must be a no-op: the queue is empty
        // and closed, and no engine may appear late.
        pending.forEach { it() }
        assertEquals(0, owner.startedEngines.size)
        Unit
    }

    @Test
    fun `a throwing release after a refused start still settles the verdict`() = runBlocking {
        val owner = Owner()
        owner.refuseStart = true
        owner.throwOnRelease = true
        // Refused start (no engine) whose release ALSO throws: the verdict must still settle,
        // bounded — an unsettled verdict would hang the caller forever.
        val verdict = kotlinx.coroutines.withTimeout(5_000) { owner.lifecycle.start() }
        assertFalse(verdict)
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
    fun `attach then die at once - both callbacks held before ONE drain, caller held until Ended`() = runBlocking {
        val pending = mutableListOf<() -> Unit>()
        val owner = Owner(
            EngineSessionLifecycle.MainScheduler(
                isOnMain = { false },
                runOnMain = { block -> pending += block },
            ),
        )
        var verdict: Boolean? = null
        val awaiting = launch(Dispatchers.Unconfined) { verdict = owner.lifecycle.start() }
        // Nothing has run: the start is admitted but its drain is still held.
        assertEquals(null, verdict)
        // Drain 1: the start is admitted (Starting). The caller is still held — the verdict
        // settles only when the attach transition runs.
        pending.removeAt(0).invoke()
        assertEquals(null, verdict)
        // Both native callbacks now queue BEFORE the next drain runs — the reviewer's exact
        // order: attach first, then the job's completion, both behind one held drain.
        val session = owner.startedEngines[0]
        owner.lifecycle.postAttached(session)
        owner.lifecycle.postEnded(session)
        // ONE drain: attach commits Live and the caller resumes ONLY because the same drain
        // then handles Ended.
        pending.removeAt(0).invoke()
        assertEquals(true, verdict)
        assertEquals(1, owner.published.size)
        assertEquals(1, owner.startedEngines.size)
        assertEquals(1, owner.deaths.size)
        assertEquals("ran_ms must be tiny for an attach-then-die", 0L, owner.deaths[0].second)
        assertFalse(owner.lifecycle.isStarted)
        assertFalse(owner.lifecycle.startedOrStarting)
        // The leftover drain block (a duplicate off-Main hand-off) is a no-op: no third attach.
        pending.removeAt(0).invoke()
        assertEquals(1, owner.startedEngines.size)
        Unit
    }

    @Test
    fun `a throwing live-stop action still leaves the session Idle and the queue alive`() = runBlocking {
        val owner = Owner()
        val first = launch(Dispatchers.Unconfined) { owner.lifecycle.start() }
        owner.lifecycle.postAttached(owner.startedEngines[0])
        first.join()
        // The live-stop ACTION throws: the state moved to Idle BEFORE it ran, so the session
        // cannot linger and the next event is still processed on the SAME owner.
        owner.throwInLiveStop = true
        assertTrue(owner.stopRecording())
        assertFalse(owner.lifecycle.isStarted)
        // The queue is alive: a subsequent start on the same owner is admitted and settles.
        owner.throwInLiveStop = false
        var verdict: Boolean? = null
        val awaiting = launch(Dispatchers.Unconfined) { verdict = owner.lifecycle.start() }
        owner.lifecycle.postAttached(owner.startedEngines.last())
        awaiting.join()
        assertEquals(true, verdict)
        Unit
    }

    @Test
    fun `off-Main post schedules exactly one drain - no lost wakeup at drain exit`() = runBlocking {
        // The scheduler hands drains to a pending queue the test controls: an off-Main post
        // enqueued just after the running drain's last receive must still run.
        val pending = mutableListOf<() -> Unit>()
        val scheduler = EngineSessionLifecycle.MainScheduler(
            isOnMain = { false },
            runOnMain = { block -> pending += block },
        )
        val owner = Owner(scheduler)
        // From "off-Main": the start is admitted and a drain is scheduled.
        var verdict: Boolean? = null
        val awaiting = launch(Dispatchers.Unconfined) { verdict = owner.lifecycle.start() }
        assertEquals(1, pending.size)
        // The drain runs; the verdict awaits the attach (the caller is suspended).
        val drain = pending.removeAt(0)
        drain()
        assertEquals(1, owner.startedEngines.size)
        assertEquals(null, verdict)
        // An attach posted off-Main after the drain exited schedules its own drain, which is
        // never skipped or lost.
        owner.lifecycle.postAttached(owner.startedEngines[0])
        assertEquals(1, pending.size)
        pending.removeAt(0).invoke()
        awaiting.join()
        assertEquals(true, verdict)
        assertEquals(1, owner.published.size)
        Unit
    }
}
