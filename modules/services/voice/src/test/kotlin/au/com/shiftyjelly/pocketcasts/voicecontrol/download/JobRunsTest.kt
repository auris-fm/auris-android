package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The system can deliver a rescheduled job to a still-bound service instance.
 * stopCurrent() then start(): the FIRST run's scope stays cancelled and its
 * flag stays true, while the SECOND run gets a live scope and a clear flag —
 * against a single shared scope/flag this fails (the second run would hang on
 * the cancelled scope or run with the stop flag still set).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JobRunsTest {

    private fun relay(scope: kotlinx.coroutines.CoroutineScope) =
        DownloadProgressNotificationRelay(
            scope = scope,
            state = kotlinx.coroutines.flow.MutableStateFlow(
                au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState.NotStarted,
            ),
            notificationFor = { null },
            post = { },
        )

    @Test
    fun `stop then start - the second run is live and the first stays stopped`() {
        val runs = JobRuns()
        val first = runs.start { relay(it) }
        runs.stopCurrent()

        val second = runs.start { relay(it) }

        assertTrue("the first run's flag must stay true", first.stopped.get())
        assertTrue(
            "the first run's scope must stay cancelled",
            first.scope.coroutineContext[Job]!!.isCancelled,
        )
        assertFalse("the second run's flag must be clear", second.stopped.get())
        assertTrue(
            "the second run's scope must be active",
            second.scope.coroutineContext[Job]!!.isActive,
        )
    }

    @Test
    fun `stopping with no run is a no-op`() {
        val runs = JobRuns()
        assertNull(runs.stopCurrent())
    }
}
