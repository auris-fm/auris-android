@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package au.com.shiftyjelly.pocketcasts.voicecontrol.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The ASR engine has a single starter — the mode-flow collector — so no start lock exists. One
 * session object carries a start attempt's identity, its job and its state: liveness is derived
 * from the session, commit and termination act only on their own session, and a stale callback is
 * a no-op by construction. These pin the silent-death contract from the Pixel finding: capture
 * threads gone while the service still believed it was started, suppressing every restart.
 */
class EngineStartStateTest {

    @Test
    fun `a failed start is not marked started and the next caller retries`() = runTest {
        val state = EngineStartState()
        var invocations = 0

        val first = state.startIfNotRunning {
            invocations++
            false to null
        }

        assertFalse(first)
        assertFalse(state.isStarted)

        val second = state.startIfNotRunning {
            invocations++
            true to null
        }

        assertTrue(second)
        assertTrue(state.isStarted)
        assertEquals(2, invocations)
    }

    @Test
    fun `a running engine is not started again`() = runTest {
        val state = EngineStartState()
        var invocations = 0
        state.startIfNotRunning {
            invocations++
            true to null
        }

        val again = state.startIfNotRunning {
            invocations++
            true to null
        }

        assertTrue(again)
        assertTrue(state.isStarted)
        assertEquals(1, invocations)
    }

    @Test
    fun `stopping allows a later start`() = runTest {
        val state = EngineStartState()
        var invocations = 0
        state.startIfNotRunning {
            invocations++
            true to null
        }

        state.onStopped()
        assertFalse(state.isStarted)

        state.startIfNotRunning {
            invocations++
            true to null
        }
        assertEquals(2, invocations)
    }

    /**
     * The engine attaches the confirmed stream inside `VoiceAsrEngine.start`, and the earcon and
     * listening notification are side effects that run afterwards. A throw from one of them must
     * not un-commit the session, or the next mode emission would start a second engine over the
     * live one.
     */
    @Test
    fun `a post-start side effect failure does not un-start the engine`() = runTest {
        val state = EngineStartState()
        var engineStarts = 0
        var sideEffectRan = false

        val result = state.startIfNotRunning(
            start = {
                engineStarts++
                true to null
            },
            onStarted = {
                sideEffectRan = true
                throw IllegalStateException("earcon/notification failed")
            },
        )

        assertTrue("a side-effect failure must not be reported as a failed start", result)
        assertTrue("the engine must remain started", state.isStarted)
        assertTrue(sideEffectRan)
        assertEquals(1, engineStarts)

        val again = state.startIfNotRunning(
            start = {
                engineStarts++
                true to null
            },
            onStarted = {},
        )
        assertTrue(again)
        assertEquals(1, engineStarts)
    }

    /**
     * A stop can arrive while a start is suspended in `ensureReady()`; the start must then abandon
     * rather than commit capture for a service that is shutting down.
     */
    @Test
    fun `a stop during a suspended start invalidates the pending attempt`() = runTest {
        val state = EngineStartState()
        var committed = false
        val ready = CompletableDeferred<Unit>()

        val job = launch {
            state.startIfNotRunning { attempt ->
                ready.await() // stands in for backend.ensureReady()
                if (!state.isCurrent(attempt)) return@startIfNotRunning false to null
                committed = true
                true to null
            }
        }

        runCurrent()
        state.invalidatePendingStart()
        ready.complete(Unit)
        advanceUntilIdle()
        job.join()

        assertFalse("a stale start must not commit capture", committed)
        assertFalse("a stale start must not be recorded as running", state.isStarted)
    }

    @Test
    fun `invalidation only affects attempts that are still pending`() = runTest {
        val state = EngineStartState()

        var committed = false
        state.startIfNotRunning { attempt ->
            // The start lambda sees the session that will own this attempt; a concurrent
            // invalidation after the commit must not un-own it.
            committed = state.isCurrent(attempt)
            true to null
        }
        assertTrue(committed)

        // A committed session stays current through an invalidation: its termination must be
        // observable, not dropped as stale.
        state.invalidatePendingStart()
        assertTrue(state.owns(currentSessionOf(state)))
    }

    private fun currentSessionOf(state: EngineStartState): EngineStartState.Session {
        val field = EngineStartState::class.java.getDeclaredField("current").apply { isAccessible = true }
        return field.get(state) as EngineStartState.Session
    }

    /**
     * The silent-death shape from the Pixel (thread dump: capture threads gone while the service
     * still believed it was started): the engine session's job ends for any reason the service's
     * termination callback never observes, and "already started" then suppresses every restart
     * trigger. Derived liveness must clear as soon as the session job is no longer active —
     * without waiting for the callback.
     */
    @Test
    fun `a session that dies silently un-starts the engine before any callback`() = runTest {
        val state = EngineStartState()
        lateinit var bound: kotlinx.coroutines.Job
        state.startIfNotRunning { attempt ->
            bound = launch { CompletableDeferred<Unit>().await() }
            runCurrent()
            true to bound
        }
        assertTrue("a live session is the engine running", state.isStarted)

        bound.cancel()
        advanceUntilIdle()

        assertFalse("a dead session must not count as started", state.isStarted)
    }

    @Test
    fun `a silently dead session does not suppress the next start`() = runTest {
        val state = EngineStartState()
        lateinit var bound: kotlinx.coroutines.Job
        state.startIfNotRunning { attempt ->
            bound = launch { CompletableDeferred<Unit>().await() }
            runCurrent()
            true to bound
        }
        bound.cancel()
        advanceUntilIdle()
        var invocations = 0

        val restarted = state.startIfNotRunning { attempt ->
            invocations++
            true to null
        }

        assertTrue("a silently dead session must not suppress a restart", restarted)
        assertEquals("start must actually run again, not be short-circuited", 1, invocations)
        assertTrue(state.isStarted)
    }

    /**
     * A stale callback is a no-op BY CONSTRUCTION: only the session that is current and
     * committed may spend the restart budget. A predecessor whose session was superseded or
     * stopped, or an attempt that never committed, owns nothing.
     */
    @Test
    fun `a termination callback acts only on its own session`() = runTest {
        val state = EngineStartState()
        lateinit var predecessor: EngineStartState.Session
        state.startIfNotRunning { attempt ->
            predecessor = attempt
            true to null
        }
        // Replacement start: the collector stopped the engine and started again.
        state.onStopped()
        lateinit var replacement: EngineStartState.Session
        state.startIfNotRunning { attempt ->
            replacement = attempt
            true to null
        }

        assertFalse("a superseded predecessor owns nothing", state.owns(predecessor))
        assertTrue("the current committed session owns its termination", state.owns(replacement))

        // An attempt that never committed owns nothing, even while current.
        val pending = state.beginAttempt()
        assertFalse("a pending attempt owns no termination", state.owns(pending))
    }

    @Test
    fun `commit precedes any main-dispatched termination callback`() = runTest {
        val state = EngineStartState()
        lateinit var bound: kotlinx.coroutines.Job
        state.startIfNotRunning { attempt ->
            // The engine attaches and the job dies BEFORE the coordinator's commit line — the
            // commit still happens in the same continuation, synchronously.
            bound = launch { CompletableDeferred<Unit>().await() }
            bound.cancel()
            true to bound
        }
        advanceUntilIdle()

        // The session committed (the start reported success), so the termination callback's
        // `owns` gate must pass even though liveness already cleared.
        val session = currentSessionOf(state)
        assertTrue("commit is not lost to an early death", session.committed)
        assertTrue("the callback must be allowed to process the death", state.owns(session))
        assertFalse("but liveness must still be derived from the dead job", state.isStarted)
    }
}
