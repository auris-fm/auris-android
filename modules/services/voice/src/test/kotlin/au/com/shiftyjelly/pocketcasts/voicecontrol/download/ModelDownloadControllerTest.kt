package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.stub
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Controls for the first-launch model download (spec: Onboarding, Model download).
 *
 * The download is a BACKGROUND JOB OUTSIDE VoiceControlService: it starts at first
 * launch on a voice-supported phone, never waits for the microphone permission,
 * survives the app going to the background, refuses to start without the free
 * space, resumes a failed file with backoff, and is not cancelled by turning voice
 * off in Settings.
 */
@RunWith(RobolectricTestRunner::class)
class ModelDownloadControllerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var filesDir: File

    private val micPermission: MicPermissionProbe = mock {
        on { isGranted } doReturn false // the download never waits for it
    }
    private val voiceEnabled: VoiceEnabledProbe = mock {
        on { isEnabled } doReturn false // downloads even when voice is off
    }
    private val languageSupport: VoiceLanguageSupport = mock {
        on { isSupported() } doReturn true
    }

    private val totalBytes = 500L * 1000 * 1000

    @Before
    fun setUp() {
        filesDir = context.getDir("test-files", Context.MODE_PRIVATE)
        filesDir.deleteRecursively()
    }

    private fun scheduler(): JobScheduler =
        context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler

    private fun controller(freeBytes: Long): ModelDownloadController =
        ModelDownloadController(
            context = context,
            totalDownloadBytes = { totalBytes },
            freeSpaceBytes = { freeBytes },
            micPermission = micPermission,
            voiceEnabled = voiceEnabled,
            languageSupport = languageSupport,
            jobScheduler = scheduler(),
            serviceComponent = ComponentName(context, ModelDownloadService::class.java),
        )

    private fun scheduledCount(): Int {
        return shadowOf(scheduler()).getPendingJob(ModelDownloadController.JOB_ID)?.let { 1 } ?: 0
    }

    // -- start rules ---------------------------------------------------------

    @Test
    fun `first launch schedules the download job`() {
        controller(freeBytes = gb(1)).startIfFirstLaunch(firstLaunch = true)
        assertEquals(1, scheduledCount())
    }

    @Test
    fun `a later launch does not schedule again`() {
        controller(freeBytes = gb(1)).startIfFirstLaunch(firstLaunch = false)
        assertEquals(0, scheduledCount())
    }

    @Test
    fun `the download starts with the microphone never granted`() {
        controller(freeBytes = gb(1)).startIfFirstLaunch(firstLaunch = true)
        org.mockito.kotlin.verify(micPermission, never()).request()
        assertEquals(1, scheduledCount())
    }

    @Test
    fun `the download starts while voice is switched off`() {
        controller(freeBytes = gb(1)).startIfFirstLaunch(firstLaunch = true)
        assertEquals(1, scheduledCount())
    }

    @Test
    fun `an unsupported language schedules nothing at launch`() {
        languageSupport.stub { on { isSupported() } doReturn false }
        controller(freeBytes = gb(1)).startIfFirstLaunch(firstLaunch = true)
        assertEquals(0, scheduledCount())
        assertTrue(controller(freeBytes = gb(1)).state.value is ModelDownloadState.NotStarted)
    }

    // -- free space ----------------------------------------------------------

    @Test
    fun `not enough free space refuses to start and reports the need`() {
        val c = controller(freeBytes = mb(100)) // 100 MB free, 500 MB needed
        c.startIfFirstLaunch(firstLaunch = true)
        assertEquals(0, scheduledCount())
        val s = c.state.value
        assertTrue("expected NeedsFreeSpace, got $s", s is ModelDownloadState.NeedsFreeSpace)
        assertEquals(totalBytes, (s as ModelDownloadState.NeedsFreeSpace).requiredBytes)
    }

    @Test
    fun `retry after freeing space schedules the job`() {
        val c = controller(freeBytes = mb(100))
        c.startIfFirstLaunch(firstLaunch = true)
        assertEquals(0, scheduledCount())
        controller(freeBytes = gb(1)).retryFrom(c.state.value)
        assertEquals(1, scheduledCount())
    }

    // -- voice off does not cancel ------------------------------------------

    @Test
    fun `turning voice off does not cancel a running download`() {
        val c = controller(freeBytes = gb(1))
        c.startIfFirstLaunch(firstLaunch = true)
        c.onVoiceEnabledChanged(enabled = false)
        // the job stays scheduled; only listening stops
        assertEquals(1, scheduledCount())
        assertFalse(c.isCancelledByVoiceToggle)
    }

    // -- state surface for the in-app line -----------------------------------

    @Test
    fun `the in-app line reads progress from the download state`() {
        val c = controller(freeBytes = gb(1))
        c.startIfFirstLaunch(firstLaunch = true)
        c.onProgress(percent = 62)
        assertEquals(62, (c.state.value as ModelDownloadState.Downloading).progressPercent)
    }

    @Test
    fun `a failure after repeated retries is reported with a retry path`() {
        val c = controller(freeBytes = gb(1))
        c.startIfFirstLaunch(firstLaunch = true)
        c.onFailed(reason = "HTTP 500")
        val s = c.state.value
        assertTrue("expected Failed, got $s", s is ModelDownloadState.Failed)
        assertTrue(c.canRetry)
    }

    @Test
    fun `settings never shows ready before verification reports it`() {
        val c = controller(freeBytes = gb(1))
        c.startIfFirstLaunch(firstLaunch = true)
        c.onProgress(percent = 99)
        assertFalse(c.state.value is ModelDownloadState.Ready)
        c.onVerifiedReady()
        assertTrue(c.state.value is ModelDownloadState.Ready)
    }

    private fun gb(g: Long) = g * 1000L * 1000L * 1000L
    private fun mb(m: Long) = m * 1000L * 1000L
}

private typealias ComponentName = android.content.ComponentName
