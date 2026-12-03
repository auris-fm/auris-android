@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package au.com.shiftyjelly.pocketcasts.voicecontrol.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The lifecycle actor is fed event orders directly: no reflection, no log waits. Each test drives
 * [EngineSessionLifecycle]'s public posting API in a reviewer-named order and asserts on the
 * acknowledged verdicts, the published capture state and the accounting callback (the budget's
 * view). The service-path wiring of the same orders lives in VoiceControlModeObserverAvailabilityTest.
 */
class EngineSessionLifecycleTest {

    private class Harness(testScope: TestScope) {
        val ended = mutableListOf<EngineSessionLifecycle.Session>()
        val lifecycle = EngineSessionLifecycle(
            onSessionEnded = { ended += it },
            actorDispatcher = StandardTestDispatcher(testScope.testScheduler),
        )

        /** A real, ACTIVE job — Live requires one; production always hands the engine's job back. */
        fun liveJob(testScope: TestScope): Job = testScope.backgroundScope.launch { CompletableDeferred<Unit>().await() }

        /** A job that has already completed. */
        fun deadJob(): Job = Job().apply { complete() }
    }

    @Test
    fun `commit with an active job is accepted as Live`() = runTest {
        val harness = Harness(this)
        val accepted = harness.lifecycle.startIfNotRunning { attempt ->
            harness.lifecycle.markAttached(attempt)
            harness.lifecycle.commit(attempt, harness.liveJob(this), 1_000L)
        }
        advanceUntilIdle()

        assertTrue(accepted)
        assertTrue("Live requires an active job", harness.lifecycle.isStarted)
        assertEquals(0, harness.ended.size)

        harness.lifecycle.postEnded(harness.lifecycle.currentSessionForTest!!)
        advanceUntilIdle()

        assertFalse(harness.lifecycle.isStarted)
        assertEquals("a Live->Ended death is accounted", 1, harness.ended.size)
    }

    @Test
    fun `a job that died before commit is rejected and accounted, never Live`() = runTest {
        val harness = Harness(this)
        val accepted = harness.lifecycle.startIfNotRunning { attempt ->
            harness.lifecycle.markAttached(attempt)
            harness.lifecycle.commit(attempt, harness.deadJob(), 1_000L)
        }
        advanceUntilIdle()

        assertFalse("the actor rejects a commit whose job already died", accepted)
        assertFalse(harness.lifecycle.isStarted)
        assertEquals("the stream WAS live: the death is accounted", 1, harness.ended.size)
    }

    @Test
    fun `an ended job after attachment but before commit still spends the credit`() = runTest {
        // Reviewer ordering 1: attachment completes, the job dies, Ended lands before Committed.
        val harness = Harness(this)
        val accepted = harness.lifecycle.startIfNotRunning { attempt ->
            harness.lifecycle.markAttached(attempt)
            harness.lifecycle.postEnded(attempt) // the job's completion handler fired first
            harness.lifecycle.commit(attempt, harness.deadJob(), 1_000L)
        }
        advanceUntilIdle()

        assertFalse(accepted)
        assertFalse(harness.lifecycle.isStarted)
        assertEquals("exactly one accounting for the one death", 1, harness.ended.size)
    }

    @Test
    fun `a start that never attached is a failed start and spends no credit`() = runTest {
        val harness = Harness(this)
        val started = harness.lifecycle.startIfNotRunning { attempt ->
            harness.lifecycle.postEnded(attempt) // job completed without ever attaching
            false
        }
        advanceUntilIdle()

        assertFalse(started)
        assertFalse(harness.lifecycle.isStarted)
        assertEquals("a failed start's completion is not a termination", 0, harness.ended.size)
    }

    @Test
    fun `a silently dead session does not suppress the next start`() = runTest {
        val harness = Harness(this)
        val job = harness.liveJob(this)
        harness.lifecycle.startIfNotRunning { attempt ->
            harness.lifecycle.markAttached(attempt)
            harness.lifecycle.commit(attempt, job, 1_000L)
        }
        advanceUntilIdle()
        job.cancel()
        // The job's completion handler posts Ended; the queue processes it and the slot frees.
        harness.lifecycle.postEnded(harness.lifecycle.currentSessionForTest!!)
        advanceUntilIdle()
        var invocations = 0

        val restarted = harness.lifecycle.startIfNotRunning { attempt ->
            invocations++
            harness.lifecycle.markAttached(attempt)
            harness.lifecycle.commit(attempt, harness.liveJob(this), 2_000L)
        }
        advanceUntilIdle()

        assertTrue("a silently dead session must not suppress a restart", restarted)
        assertEquals(1, invocations)
        assertTrue(harness.lifecycle.isStarted)
    }

    @Test
    fun `a superseded pending start is rejected on commit and spends no credit`() = runTest {
        val harness = Harness(this)
        val superseded = harness.lifecycle.beginAttempt()!!
        harness.lifecycle.supersedePending()
        harness.lifecycle.settle()

        harness.lifecycle.markAttached(superseded) // arrives after the slot freed: ignored
        val accepted = harness.lifecycle.commit(superseded, harness.liveJob(this), 1_000L)
        harness.lifecycle.postEnded(superseded)
        advanceUntilIdle()

        assertFalse("a superseded session cannot become Live", accepted)
        assertFalse(harness.lifecycle.isStarted)
        assertEquals("a superseded session owes no termination accounting", 0, harness.ended.size)
    }

    @Test
    fun `a late predecessor callback after a replacement starts is a no-op`() = runTest {
        // Reviewer ordering 2: the predecessor's termination callback arrives AFTER a replacement
        // start is live. The predecessor already got its accounting from its own Ended; the late
        // callback must not double-spend.
        val harness = Harness(this)
        val predecessorJob = harness.liveJob(this)
        var predecessor: EngineSessionLifecycle.Session? = null
        harness.lifecycle.startIfNotRunning { attempt ->
            predecessor = attempt
            harness.lifecycle.markAttached(attempt)
            harness.lifecycle.commit(attempt, predecessorJob, 1_000L)
        }
        advanceUntilIdle()
        predecessorJob.cancel()
        harness.lifecycle.postEnded(predecessor!!)
        advanceUntilIdle()
        assertEquals(1, harness.ended.size)

        harness.lifecycle.startIfNotRunning { attempt ->
            harness.lifecycle.markAttached(attempt)
            harness.lifecycle.commit(attempt, harness.liveJob(this), 2_000L)
        }
        advanceUntilIdle()
        assertTrue(harness.lifecycle.isStarted)

        harness.lifecycle.postEnded(predecessor) // the late callback, on the live replacement
        advanceUntilIdle()

        assertEquals("the stale callback must not account again", 1, harness.ended.size)
        assertTrue("the replacement stays live", harness.lifecycle.isStarted)
    }

    @Test
    fun `an intentional stop ends without termination accounting`() = runTest {
        val harness = Harness(this)
        harness.lifecycle.startIfNotRunning { attempt ->
            harness.lifecycle.markAttached(attempt)
            harness.lifecycle.commit(attempt, harness.liveJob(this), 1_000L)
        }
        advanceUntilIdle()

        harness.lifecycle.stop()
        advanceUntilIdle()

        assertFalse(harness.lifecycle.isStarted)
        assertEquals("the stop path owns its own logging; no termination accounting", 0, harness.ended.size)
    }

    @Test
    fun `a committed session is not dropped as stale by a supersede`() = runTest {
        // invalidate/supersede targets PENDING starts only: a committed session's termination
        // must stay observable.
        val harness = Harness(this)
        val job = harness.liveJob(this)
        harness.lifecycle.startIfNotRunning { attempt ->
            harness.lifecycle.markAttached(attempt)
            harness.lifecycle.commit(attempt, job, 1_000L)
        }
        advanceUntilIdle()
        harness.lifecycle.supersedePending()
        harness.lifecycle.settle()

        assertTrue("a committed session is not superseded", harness.lifecycle.isStarted)

        job.cancel()
        harness.lifecycle.postEnded(harness.lifecycle.currentSessionForTest!!)
        advanceUntilIdle()
        assertEquals("its death is still accounted", 1, harness.ended.size)
    }

    @Test
    fun `a stop frees the slot in order for the next start`() = runTest {
        // Teardown order: stop posted and processed BEFORE the engine is cancelled; the next
        // user-visible start (a fresh onStartCommand) is admitted by the owner, not guessed.
        val harness = Harness(this)
        harness.lifecycle.stop()
        harness.lifecycle.settle()

        val next = harness.lifecycle.beginAttempt()
        advanceUntilIdle()

        assertTrue("the processed stop freed the slot for the next start", next != null)
        assertTrue("the accepted session is Starting, not yet Live", !harness.lifecycle.isStarted)
    }
}
