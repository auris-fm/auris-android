package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * The download's progress notification (Onboarding: "It shows whatever progress notification
 * the platform requires for a long download"): a quiet ongoing notification while the models
 * download, gone when they are verified-ready, the free-space refusal text when there is not
 * enough room, and an error line when repeated retries failed.
 */
@RunWith(RobolectricTestRunner::class)
class ModelDownloadNotificationsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.deleteNotificationChannel(ModelDownloadNotifications.CHANNEL_ID)
    }

    private fun notifier() = ModelDownloadNotifications(context)

    @Test
    fun `a quiet channel exists for the download`() {
        notifier().ensureChannel()
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = nm.getNotificationChannel(ModelDownloadNotifications.CHANNEL_ID)
        assertTrue(channel != null && channel.importance <= NotificationManager.IMPORTANCE_LOW)
    }

    @Test
    fun `a downloading state shows ongoing progress`() {
        val n = notifier().notificationFor(ModelDownloadState.Downloading(progressPercent = 62))
        val shadow = shadowOf(n!!)
        assertTrue(n.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals(62, shadow.progress)
        assertTrue(textOf(n).contains("62"))
    }

    @Test
    fun `a verified-ready state cancels the notification`() {
        assertNull(notifier().notificationFor(ModelDownloadState.Ready))
    }

    @Test
    fun `the free-space refusal names the missing size`() {
        val n = notifier().notificationFor(ModelDownloadState.NeedsFreeSpace(requiredBytes = 500_000_000))
        assertTrue(textOf(n!!).contains("500"))
    }

    @Test
    fun `a failed download shows the failure line`() {
        val n = notifier().notificationFor(ModelDownloadState.Failed(reason = "HTTP 500"))
        assertTrue(textOf(n!!).isNotEmpty())
    }

    private fun textOf(n: Notification): String {
        val ex = n.extras
        return ex.getCharSequence(Notification.EXTRA_TITLE).toString() + " " +
            ex.getCharSequence(Notification.EXTRA_TEXT).toString()
    }
}
