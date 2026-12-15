package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * One job start's download work. After a system STOP (constraints changed,
 * the user stopped the job) the run must neither report failure nor finish:
 * a stop is not a failure, the shade stays empty, and the rescheduled run
 * redoes the work. The stop suppresses both onFailed and finish — including
 * failures that arrive as a Result wrapping the cancellation — and a
 * CancellationException is rethrown, never turned into a failure.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DownloadJobWorkTest {

    private var stopped = false
    private var failedWith: String? = null
    private val finished = mutableListOf<Boolean>()

    private fun work() = DownloadJobWork<AsrBackendLike>({ stopped })

    private class AsrBackendLike
    private val backend = AsrBackendLike()

    private suspend fun runWork(
        select: suspend () -> AsrBackendLike? = { backend },
        asr: suspend (AsrBackendLike) -> Result<Unit> = { Result.success(Unit) },
        lfm: suspend () -> Result<Unit> = { Result.success(Unit) },
        warm: suspend () -> Result<Unit> = { Result.success(Unit) },
    ) = work().run(
        selectBackend = select,
        ensureAsr = asr,
        ensureLfm = lfm,
        warmTranslation = warm,
        onReady = { },
        onFailed = { failedWith = it },
        finish = { finished += it },
    )

    @Test
    fun `a stopped job does not report failure or finish when the work sees the cancellation`() = runTest {
        stopped = true
        var rethrown: Throwable? = null
        try {
            runWork(asr = { throw CancellationException("job stopped") })
        } catch (t: CancellationException) {
            rethrown = t
        }
        assertTrue("the cancellation must be rethrown, not swallowed", rethrown != null)
        assertEquals("a stopped job must not report failure", null, failedWith)
        assertTrue("jobFinished must never be called after a stop", finished.isEmpty())
    }

    @Test
    fun `a stopped job suppresses Result-carried failures`() = runTest {
        stopped = true
        runWork(asr = { Result.failure(IllegalStateException("connection reset")) })
        assertEquals(null, failedWith)
        assertTrue(finished.isEmpty())
    }

    @Test
    fun `a fresh run after a stopped one runs and reports again`() = runTest {
        stopped = true
        try {
            runWork(asr = { throw CancellationException("job stopped") })
        } catch (_: CancellationException) {
        }
        stopped = false // the second onStartJob creates a fresh per-run flag
        failedWith = null
        runWork(asr = { Result.failure(IllegalStateException("HTTP 500")) })
        assertEquals("the rescheduled run must run and report again", "HTTP 500", failedWith)
        assertEquals(listOf(true), finished)
    }

    @Test
    fun `a running job still reports failure and finishes for reschedule`() = runTest {
        runWork(asr = { Result.failure(IllegalStateException("HTTP 500")) })
        assertEquals("HTTP 500", failedWith)
        assertEquals(listOf(true), finished)
    }

    @Test
    fun `a running job finishes without reschedule when everything is ready`() = runTest {
        runWork()
        assertEquals(null, failedWith)
        assertEquals(listOf(false), finished)
    }
}
