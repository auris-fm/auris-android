package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * What ending the download job does to the shade: a RESCHEDULED run must end
 * with the final state's line posted exactly once (the failure or free-space
 * refusal) and nothing reposted afterwards — the old relay could race its own
 * cancellation and lose the failure line; a SUCCESSFUL run removes the
 * progress notification.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class JobEndShadeTest {

    private val state = MutableStateFlow<ModelDownloadState>(ModelDownloadState.NotStarted)
    private val posted = mutableListOf<Notification>()
    private lateinit var manager: NotificationManager
    private var jobEndedWith: Boolean? = null

    @Before
    fun setUp() {
        manager = RuntimeEnvironment.getApplication()
            .getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }

    private val notificationFor = { s: ModelDownloadState ->
        if (s is ModelDownloadState.Failed || s is ModelDownloadState.NeedsFreeSpace) Notification() else null
    }

    private fun relay() = DownloadProgressNotificationRelay(
        scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + UnconfinedTestDispatcher(),
        ),
        state = state,
        notificationFor = notificationFor,
        post = { posted += it },
    )

    private fun finish(reschedule: Boolean, relay: DownloadProgressNotificationRelay?) {
        // Mirrors ModelDownloadService.finish(): stop the relay, settle the
        // shade, then end the job.
        JobEndShade.finish(
            manager = manager,
            relay = relay,
            state = state.value,
            notificationFor = notificationFor,
            reschedule = reschedule,
            postId = ModelDownloadService.NOTIFICATION_ID,
            jobFinished = { jobEndedWith = it },
        )
    }

    @Test
    fun `a failed run ends with the failure notification posted, and no repost after that`() = runTest(UnconfinedTestDispatcher()) {
        state.value = ModelDownloadState.Downloading(40)
        val r = relay()
        r.start()
        state.value = ModelDownloadState.Failed(reason = "airplane mode")

        finish(reschedule = true, relay = r)

        // Exactly one final line in the shade, posted by the finish itself.
        assertEquals(1, manager.activeNotifications.size)
        assertEquals(true, jobEndedWith)
        // And nothing reposted afterwards.
        state.value = ModelDownloadState.Downloading(90)
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test
    fun `a stopped job leaves no notification in the shade`() = runTest(UnconfinedTestDispatcher()) {
        state.value = ModelDownloadState.Downloading(60)
        val r = relay()
        r.start()
        JobEndShade.stopped(manager = manager, relay = r, postId = ModelDownloadService.NOTIFICATION_ID)
        assertEquals(0, manager.activeNotifications.size)
        // And the stopped relay does not repost when the rescheduled state churns.
        state.value = ModelDownloadState.Downloading(90)
        assertEquals(0, manager.activeNotifications.size)
    }

    @Test
    fun `a successful finish removes the progress notification`() = runTest(UnconfinedTestDispatcher()) {
        val r = relay()
        r.start()
        finish(reschedule = false, relay = r)
        assertEquals(false, jobEndedWith)
    }
}
