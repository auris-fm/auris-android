package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.stub
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * The disk-derived state must exist BEFORE the first listening start can read it: the
 * controller hashes ~470 MB to verify, and a voice start seconds after process start must
 * WAIT for that first disk check rather than reading NotStarted and stopping (the
 * startup race in the gate). Also pinned here: a schedule refused because the app is not
 * visible is caught, not crashed on, and the next foreground start schedules.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ModelDownloadStartupTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private lateinit var scope: kotlinx.coroutines.CoroutineScope

    private val translation = object : TranslationModelAvailability {
        override fun isReady(sourceLanguage: String): Boolean = true
        override suspend fun awaitInitialLoad() = Unit
    }

    @Before
    fun setUp() {
        scope = kotlinx.coroutines.CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        (context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler).cancelAll()
    }

    private fun scheduler(): JobScheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler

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
    fun `a listening start is blocked while the models are not verified ready`() = runTest {
        // The gate's `models_ready` rule is `Allowed` from construction (the readiness report is
        // only ever flipped to ready), so step 4 WITH THE MODELS MISSING is refused here: the
        // service's ensureModelsReady() asks this gate and stops itself on a Block.
        val c = controller(verifiedOnDisk = false)

        val decision = ModelReadinessGate.decideFor(c)

        assertTrue("a start without the models must be refused, got $decision", decision is ModelReadinessGate.Decision.Block)
    }

    @Test
    fun `foregrounding while the job is pending does not schedule again`() = runTest {
        // Review round 3: scheduling an already-running JOB_ID STOPS the running job. A user
        // who switches apps during the download must not kill it by coming back.
        var scheduleCalls = 0
        val pending = java.util.concurrent.atomic.AtomicReference<android.app.job.JobInfo?>(null)
        val counting = mock<JobScheduler>()
        org.mockito.kotlin.whenever(counting.schedule(org.mockito.kotlin.any())).thenAnswer {
            scheduleCalls += 1
            pending.set(it.getArgument(0))
            JobScheduler.RESULT_SUCCESS
        }
        org.mockito.kotlin.whenever(counting.getPendingJob(org.mockito.kotlin.any())).thenAnswer {
            pending.get()
        }
        val c = ModelDownloadController(
            verifyReadyOnDisk = DiskVerifier(
                modelsVerified = { false },
                sourceLanguage = { "en" },
                translationAvailability = translation,
            ),
            missingBytes = { 100L },
            freeSpaceBytes = { Long.MAX_VALUE },
            languageSupport = object : VoiceLanguageSupport {
                override fun isSupported(): Boolean = true
            },
            jobScheduler = counting,
            serviceComponent = ComponentName(context, ModelDownloadService::class.java),
            managerState = { MutableStateFlow(null) },
            scope = scope,
        )
        c.onAppForegrounded()
        assertEquals(1, scheduleCalls)
        assertTrue(pending.get() != null)
        c.onAppForegrounded() // job still pending: no new schedule
        assertEquals(1, scheduleCalls)
    }

    @Test
    fun `overall percent never shows 100 before the end of the whole set`() = runTest {
        // Review round 3: per-seen-file sums hit 100% when the FIRST file finishes and then
        // stick there via the high-water mark. The percent must come from the bytes still to
        // write against the set total captured when the job was scheduled.
        val progress = MutableStateFlow<ModelDownloadController.DownloadProgress?>(null)
        var missingNow = 300L
        val c = ModelDownloadController(
            verifyReadyOnDisk = DiskVerifier(
                modelsVerified = { false },
                sourceLanguage = { "en" },
                translationAvailability = translation,
            ),
            missingBytes = { missingNow },
            freeSpaceBytes = { Long.MAX_VALUE },
            languageSupport = object : VoiceLanguageSupport {
                override fun isSupported(): Boolean = true
            },
            jobScheduler = realScheduler(),
            serviceComponent = ComponentName(context, ModelDownloadService::class.java),
            managerState = { progress },
            scope = scope,
        )
        c.onAppForegrounded() // schedules with the set total = 300
        missingNow = 100L // file 1 done (200 B); file 2 (100 B) remains
        progress.value = ModelDownloadController.DownloadProgress(bytesDone = 200, bytesTotal = 200)
        val duringFile1 = downloadingPercent(c)
        assertTrue("percent during first file must be < 100, was $duringFile1", duringFile1 in 1..99)
        missingNow = 100L // file 1 done; file 2 (100 B) remains
        progress.value = ModelDownloadController.DownloadProgress(bytesDone = 50, bytesTotal = 100)
        val mid = downloadingPercent(c)
        assertTrue("percent must climb, was $mid", mid >= duringFile1)
        missingNow = 0L
        progress.value = ModelDownloadController.DownloadProgress(bytesDone = 100, bytesTotal = 100)
        assertEquals(100, downloadingPercent(c))
    }

    @Test
    fun `a gate decision during the first disk check waits for it`() = runTest {
        // Review round 3: the real call site must await, not read state.value once.
        val gate = kotlinx.coroutines.CompletableDeferred<Boolean>()
        val c = ModelDownloadController(
            verifyReadyOnDisk = DiskVerifier(
                modelsVerified = { gate.await() },
                sourceLanguage = { "en" },
                translationAvailability = translation,
            ),
            missingBytes = { 0L },
            freeSpaceBytes = { Long.MAX_VALUE },
            languageSupport = object : VoiceLanguageSupport {
                override fun isSupported(): Boolean = true
            },
            jobScheduler = realScheduler(),
            serviceComponent = ComponentName(context, ModelDownloadService::class.java),
            managerState = { MutableStateFlow(null) },
            scope = scope,
        )
        val decision = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).async {
            ModelReadinessGate.decideFor(c)
        }
        kotlinx.coroutines.delay(50)
        assertTrue("decision must not complete before the first disk check", !decision.isCompleted)
        gate.complete(true)
        assertTrue(decision.await() is ModelReadinessGate.Decision.Admit)
    }

    @Test
    fun `resume path with a pending job from before process death never shows 100 early`() = runTest {
        // Review round 4: after process death the job is still pending, so no schedule runs
        // in this process and no set total was captured. The total must come from the
        // job's extras (or one recompute), NOT the seen-file sums that hit 100% when the
        // first file finishes.
        val progress = MutableStateFlow<ModelDownloadController.DownloadProgress?>(null)
        var missingNow = 300L
        val pending = java.util.concurrent.atomic.AtomicReference<android.app.job.JobInfo?>(
            realScheduler().getPendingJob(ModelDownloadController.JOB_ID),
        )
        val scheduler = mock<JobScheduler>()
        org.mockito.kotlin.whenever(scheduler.getPendingJob(org.mockito.kotlin.any())).thenAnswer { pending.get() }
        val c = ModelDownloadController(
            verifyReadyOnDisk = DiskVerifier(
                modelsVerified = { false },
                sourceLanguage = { "en" },
                translationAvailability = translation,
            ),
            missingBytes = { missingNow },
            freeSpaceBytes = { Long.MAX_VALUE },
            languageSupport = object : VoiceLanguageSupport {
                override fun isSupported(): Boolean = true
            },
            jobScheduler = scheduler,
            serviceComponent = ComponentName(context, ModelDownloadService::class.java),
            managerState = { progress },
            scope = scope,
        )
        // Pending job from a previous process: foreground skips scheduling.
        val extras = android.os.PersistableBundle().apply {
            putLong(ModelDownloadController.KEY_REQUIRED_BYTES, 300L)
        }
        pending.set(mock<android.app.job.JobInfo> { on { this.extras } doReturn extras })
        c.onAppForegrounded()
        // The OS-rescheduled job starts: onStartJob hands the job's extras over. This (not
        // a fresh schedule) must move the state to Downloading, or the notification would
        // freeze at 0% for the whole resumed download (device round 4: exactly that).
        c.onJobStarted(totalBytes = 300L)
        missingNow = 100L // file 1 (200 B) done, file 2 (100 B) remains
        progress.value = ModelDownloadController.DownloadProgress(bytesDone = 200, bytesTotal = 200)
        val duringFile1 = downloadingPercent(c)
        assertTrue("percent during first file must be < 100, was $duringFile1", duringFile1 in 1..99)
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
        var missingNow = 300L
        val c = ModelDownloadController(
            verifyReadyOnDisk = DiskVerifier(
                modelsVerified = { false },
                sourceLanguage = { "en" },
                translationAvailability = translation,
            ),
            missingBytes = { missingNow },
            freeSpaceBytes = { Long.MAX_VALUE },
            languageSupport = object : VoiceLanguageSupport {
                override fun isSupported(): Boolean = true
            },
            jobScheduler = realScheduler(),
            serviceComponent = ComponentName(context, ModelDownloadService::class.java),
            managerState = { flow },
            scope = scope,
        )
        c.refreshOnStart()
        c.onAppForegrounded()
        missingNow = 150L
        flow.value = ModelDownloadController.DownloadProgress(bytesDone = 150, bytesTotal = 150)
        assertEquals(50, (c.state.value as ModelDownloadState.Downloading).progressPercent)
        // The second file starts: raw per-file percentage restarts, the OVERALL one must not.
        missingNow = 110L
        flow.value = ModelDownloadController.DownloadProgress(bytesDone = 40, bytesTotal = 110)
        val s = (c.state.value as ModelDownloadState.Downloading).progressPercent
        assertTrue("overall percent must not drop from 50, got $s", s >= 50)
    }

    private fun downloadingPercent(c: ModelDownloadController): Int = (c.state.value as? ModelDownloadState.Downloading)?.progressPercent ?: -1

    private fun realScheduler(): JobScheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler

    private fun pendingJob() = org.robolectric.Shadows.shadowOf(realScheduler()).getPendingJob(ModelDownloadController.JOB_ID)
}
