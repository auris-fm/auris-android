package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.stub
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.junit.runner.RunWith
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context

/**
 * The disk-derived state must exist BEFORE the first listening start can read it: the
 * controller hashes ~470 MB to verify, and a voice start seconds after process start must
 * WAIT for that first disk check rather than reading NotStarted and stopping (review: the
 * startup race in the gate). Also pinned here: a schedule refused because the app is not
 * visible is caught, not crashed on, and the next foreground start schedules.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ModelDownloadStartupTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private lateinit var scope: kotlinx.coroutines.CoroutineScope

    private val translation = object : TranslationModelAvailability {
        override suspend fun isDownloaded(sourceLanguage: String): Boolean = true
    }

    @Before
    fun setUp() {
        scope = kotlinx.coroutines.CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        (context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler).cancelAll()
    }

    private fun scheduler(): JobScheduler =
        context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler

    private fun controller(
        verifiedOnDisk: Boolean,
        progressFlow: MutableStateFlow<ModelDownloadController.DownloadProgress> =
            MutableStateFlow(ModelDownloadController.DownloadProgress(bytesDone = 0, bytesTotal = 0)),
    ): ModelDownloadController = ModelDownloadController(
        verifyReadyOnDisk = DiskVerifier(
            modelsVerified = { verifiedOnDisk },
            sourceLanguage = { "en" },
            translationAvailability = translation,
        ),
        missingBytes = { 100L },
        freeSpaceBytes = { Long.MAX_VALUE },
        languageSupport = object : VoiceLanguageSupport {
            override fun isSupported(): Boolean = true
        },
        jobScheduler = scheduler(),
        serviceComponent = ComponentName(context, ModelDownloadService::class.java),
        managerState = { progressFlow },
        scope = scope,
    )

    @Test
    fun `awaitDiskState waits for the first disk check and reports ready`() = runTest {
        val c = controller(verifiedOnDisk = true)
        val s = c.awaitDiskState()
        assertTrue("expected Ready after the disk check, got $s", s is ModelDownloadState.Ready)
    }

    @Test
    fun `awaitDiskState reports not-ready when verification fails`() = runTest {
        val c = controller(verifiedOnDisk = false)
        val s = c.awaitDiskState()
        assertTrue(s !is ModelDownloadState.Ready)
    }

    @Test
    fun `a refused schedule does not crash and does not fail the state`() = runTest {
        // The platform refuses (e.g. app not visible): the controller must neither crash nor
        // surface Failed — the next foreground retries (pinned by the scheduling tests).
        val shadow = org.robolectric.Shadows.shadowOf(realScheduler())
        shadow.failOnJob(ModelDownloadController.JOB_ID)
        val c = controller(verifiedOnDisk = false)
        c.onAppForegrounded() // must not throw
        assertEquals(null, pendingJob())
        assertTrue(c.state.value !is ModelDownloadState.Failed)
    }

    // -- byte-weighted monotonic progress ------------------------------------

    @Test
    fun `overall progress is byte-weighted and never goes backwards`() = runTest {
        val flow = MutableStateFlow(ModelDownloadController.DownloadProgress(bytesDone = 0, bytesTotal = 0))
        val c = controller(verifiedOnDisk = false, progressFlow = flow)
        c.startIfFirstLaunch(firstLaunch = true)
        c.onAppForegrounded()
        flow.value = ModelDownloadController.DownloadProgress(bytesDone = 100, bytesTotal = 200)
        assertEquals(50, (c.state.value as ModelDownloadState.Downloading).progressPercent)
        // The second file starts: raw per-file percentage restarts, the OVERALL one must not.
        flow.value = ModelDownloadController.DownloadProgress(bytesDone = 110, bytesTotal = 300)
        val s = (c.state.value as ModelDownloadState.Downloading).progressPercent
        assertTrue("overall percent must not drop from 50, got $s", s >= 50)
    }

    private fun realScheduler(): JobScheduler =
        context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler

    private fun pendingJob() =
        org.robolectric.Shadows.shadowOf(realScheduler()).getPendingJob(ModelDownloadController.JOB_ID)
}

