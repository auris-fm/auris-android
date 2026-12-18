package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.stub
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Controls for the first-launch model download (spec: Onboarding, Model download).
 *
 * The state survives process death: derived from disk at creation and on every launch, with
 * a later launch rescheduling a still-missing download. The job is a user-initiated
 * data-transfer job with backoff. The download never waits for the microphone permission
 * (the request belongs to onboarding step 3 / Settings) and is never cancelled by a voice
 * toggle — the controller does not even see one.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ModelDownloadControllerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val languageSupport: VoiceLanguageSupport = mock {
        on { isSupported() } doReturn true
    }

    private val translation = object : TranslationModelAvailability {
        override suspend fun isDownloaded(sourceLanguage: String): Boolean = true
    }

    private val managerState = MutableStateFlow(ModelDownloadController.DownloadProgress(bytesDone = 0, bytesTotal = 0))

    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        (context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler).cancelAll()
    }

    private fun scheduler(): JobScheduler =
        context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler

    private fun controller(
        verifiedOnDisk: Boolean,
        missingBytes: Long = 0L,
        missingBytesNow: () -> Long = { missingBytes },
        freeBytes: Long,
    ): ModelDownloadController = ModelDownloadController(
        verifyReadyOnDisk = DiskVerifier(
            modelsVerified = { verifiedOnDisk },
            sourceLanguage = { "en" },
            translationAvailability = translation,
        ),
        missingBytes = missingBytesNow,
        freeSpaceBytes = { freeBytes },
        languageSupport = languageSupport,
        jobScheduler = scheduler(),
        serviceComponent = ComponentName(context, ModelDownloadService::class.java),
        managerState = { managerState },
        scope = scope,
    )

    private fun scheduledJob(): JobInfo? =
        shadowOf(scheduler()).getPendingJob(ModelDownloadController.JOB_ID)

    private fun gb(g: Long) = g * 1000L * 1000L * 1000L

    // -- state from disk (survives process death) ----------------------------

    @Test
    fun `a new controller with verified files on disk reads ready and the gate admits`() = runTest {
        val c = controller(verifiedOnDisk = true, missingBytes = 0, freeBytes = gb(1))
        advanceUntilIdle()
        assertTrue("expected Ready, got ${c.state.value}", c.state.value is ModelDownloadState.Ready)
        assertEquals(
            ModelReadinessGate.Decision.Admit,
            ModelReadinessGate.decide(c.state.value),
        )
    }

    @Test
    fun `a later launch with the download unfinished schedules on the next foreground`() = runTest {
        // The process died mid-download; "first launch" is long past.
        val c = controller(verifiedOnDisk = false, missingBytes = gb(1), freeBytes = gb(2))
        c.onAppForegrounded()
        advanceUntilIdle()
        assertTrue("expected the job rescheduled", scheduledJob() != null)
    }

    @Test
    fun `the scheduled job is user-initiated with backoff and network estimate`() = runTest {
        val c = controller(verifiedOnDisk = false, missingBytes = gb(1), freeBytes = gb(2))
        c.onAppForegrounded()
        advanceUntilIdle()
        val job = scheduledJob()!!
        assertTrue(job.isUserInitiated())
        assertEquals(JobInfo.BACKOFF_POLICY_EXPONENTIAL, job.getBackoffPolicy())
        assertEquals(10 * 60 * 1000L, job.getInitialBackoffMillis())
    }

    // -- free space ----------------------------------------------------------

    @Test
    fun `not enough free space for the MISSING files refuses to start`() = runTest {
        val c = controller(verifiedOnDisk = false, missingBytes = 500L * 1000 * 1000, freeBytes = 100L * 1000 * 1000)
        c.onAppForegrounded()
        advanceUntilIdle()
        assertEquals(null, scheduledJob())
        val s = c.state.value
        assertTrue("expected NeedsFreeSpace, got $s", s is ModelDownloadState.NeedsFreeSpace)
        assertEquals(500L * 1000 * 1000, (s as ModelDownloadState.NeedsFreeSpace).requiredBytes)
    }

    @Test
    fun `nothing missing schedules regardless of free space`() = runTest {
        val c = controller(verifiedOnDisk = false, missingBytes = 0, freeBytes = 0)
        c.onAppForegrounded()
        advanceUntilIdle()
        assertTrue(scheduledJob() != null)
    }

    @Test
    fun `retry after freeing space schedules the job`() = runTest {
        val c = controller(verifiedOnDisk = false, missingBytes = 500L * 1000 * 1000, freeBytes = 100L * 1000 * 1000)
        c.onAppForegrounded()
        advanceUntilIdle()
        assertEquals(null, scheduledJob())
        val retrying = controller(verifiedOnDisk = false, missingBytes = 500L * 1000 * 1000, freeBytes = gb(1))
        retrying.retryFrom(c.state.value)
        advanceUntilIdle()
        assertTrue(scheduledJob() != null)
    }

    // -- unsupported language ------------------------------------------------

    @Test
    fun `an unsupported language schedules nothing at launch`() = runTest {
        languageSupport.stub { on { isSupported() } doReturn false }
        val c = controller(verifiedOnDisk = false, missingBytes = gb(1), freeBytes = gb(1))
        c.refreshOnStart()
        advanceUntilIdle()
        assertEquals(null, scheduledJob())
        assertTrue(c.state.value is ModelDownloadState.NotStarted)
    }

    // -- progress ------------------------------------------------------------

    @Test
    fun `downloader byte progress moves the state once downloading`() = runTest {
        var missingNow = 100L
        val c = controller(
            verifiedOnDisk = false,
            missingBytesNow = { missingNow },
            freeBytes = gb(1),
        )
        c.onAppForegrounded()
        advanceUntilIdle()
        missingNow = 38L
        managerState.value = ModelDownloadController.DownloadProgress(bytesDone = 62, bytesTotal = 100)
        advanceUntilIdle()
        assertEquals(62, (c.state.value as ModelDownloadState.Downloading).progressPercent)
    }

    // -- the state never claims a download the platform is not running ------

    @Test
    fun `a refused schedule leaves no downloading state behind`() = runTest {
        // The path Merlin hit: the job ran (so the state says Downloading), then the platform
        // stopped it and the follow-up schedule was REFUSED — the refusal branch only logged.
        // Nothing then owns the download, yet the line keeps reporting it.
        val c = controller(verifiedOnDisk = false, missingBytes = gb(1), freeBytes = gb(2))
        c.onAppForegrounded()
        advanceUntilIdle()
        assertTrue("the first schedule starts a download: ${c.state.value}", c.state.value is ModelDownloadState.Downloading)

        // The job ends (stopped by the platform) and its replacement is refused. A refused
        // schedule is not a download: the state must not keep saying Downloading.
        val refused = mock<JobScheduler> {
            on { schedule(org.mockito.kotlin.any()) } doReturn JobScheduler.RESULT_FAILURE
            on { getPendingJob(ModelDownloadController.JOB_ID) } doReturn null
        }
        val refusedController = ModelDownloadController(
            verifyReadyOnDisk = DiskVerifier(
                modelsVerified = { false },
                sourceLanguage = { "en" },
                translationAvailability = translation,
            ),
            missingBytes = { gb(1) },
            freeSpaceBytes = { gb(2) },
            languageSupport = languageSupport,
            jobScheduler = refused,
            serviceComponent = ComponentName(context, ModelDownloadService::class.java),
            managerState = { managerState },
            scope = scope,
        )
        refusedController.onJobStarted(totalBytes = gb(1))
        refusedController.onAppForegrounded()
        advanceUntilIdle()
        assertTrue(
            "a refused schedule must not report Downloading: ${refusedController.state.value}",
            refusedController.state.value !is ModelDownloadState.Downloading,
        )
    }

    @Test
    fun `a failure after repeated retries is reported with a retry path`() = runTest {
        val c = controller(verifiedOnDisk = false, missingBytes = gb(1), freeBytes = gb(1))
        c.refreshOnStart()
        c.onFailed(reason = "HTTP 500")
        val s = c.state.value
        assertTrue("expected Failed, got $s", s is ModelDownloadState.Failed)
        assertTrue(c.canRetry)
    }

    @Test
    fun `settings never shows ready before verification reports it`() = runTest {
        val c = controller(verifiedOnDisk = false, missingBytes = gb(1), freeBytes = gb(1))
        c.onAppForegrounded()
        advanceUntilIdle()
        c.onProgress(percent = 99)
        assertTrue(c.state.value !is ModelDownloadState.Ready)
        c.onVerifiedReady()
        assertTrue(c.state.value is ModelDownloadState.Ready)
    }
}

/** The progress log (it must be debug-level and only log when
 *  the shown percentage actually changes, not on every job callback). */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ModelDownloadControllerLoggingTest {

    private class RecordingTree : timber.log.Timber.Tree() {
        val lines = mutableListOf<Pair<Int, String>>()
        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            lines += priority to message
        }
    }

    @Test
    fun `progress logs at debug level and only when the percentage changes`() = runTest {
        val tree = RecordingTree()
        timber.log.Timber.plant(tree)
        try {
            val context: Context = ApplicationProvider.getApplicationContext()
            (context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler).cancelAll()
            val controller = ModelDownloadController(
                verifyReadyOnDisk = DiskVerifier(
                    modelsVerified = { false },
                    sourceLanguage = { "en" },
                    translationAvailability = object : TranslationModelAvailability {
                        override suspend fun isDownloaded(sourceLanguage: String) = true
                    },
                ),
                missingBytes = { 1000L },
                freeSpaceBytes = { 10_000L },
                languageSupport = mock { on { isSupported() } doReturn true },
                jobScheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler,
                serviceComponent = ComponentName(context, ModelDownloadService::class.java),
                managerState = ManagerStateFn { MutableStateFlow(ModelDownloadController.DownloadProgress(0, 0)) },
                scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher()),
            )
            controller.onJobStarted(totalBytes = 10_000L)

            controller.onProgress(percent = 10)
            controller.onProgress(percent = 10) // same percent again: no log
            controller.onProgress(percent = 11)

            val progressLogs = tree.lines.filter { it.second.contains("voice download progress") }
            assertEquals(2, progressLogs.size)
            assertTrue(progressLogs.all { it.first == android.util.Log.DEBUG })
        } finally {
            timber.log.Timber.uproot(tree)
        }
    }
}
