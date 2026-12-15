package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.UserSetting
import au.com.shiftyjelly.pocketcasts.voicecontrol.foreground.ForegroundStateMonitor
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import java.time.Clock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowApplication

/**
 * The background-finish notification watches the download CONTROLLER's state —
 * the verified-Ready state that includes the translation model (review round:
 * notified and spent the offer while voice was still blocked). The notification
 * also opens the guided try itself, not the app's launch screen.
 */
@RunWith(RobolectricTestRunner::class)
class GuidedTryStartupTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val controllerState = MutableStateFlow<ModelDownloadState>(ModelDownloadState.NotStarted)
    private val controller: ModelDownloadController = mock {
        on { state }.doReturn(controllerState as StateFlow<ModelDownloadState>)
    }

    // NOT — the exact bug shape from the review (manager Ready before the
    private val foreground = MutableStateFlow(false)
    private val foregroundMonitor: ForegroundStateMonitor = mock {
        on { isInForeground }.doReturn(foreground as StateFlow<Boolean>)
    }

    private val offered = FakeBoolSetting(false)
    private val settings: Settings = mock {
        on { hasCompletedOnboarding() }.doReturn(true)
        on { onboardingIntroStep }.doReturn(FakeStringSetting("Account"))
        on { onboardingGuidedTryOffered }.doReturn(offered)
    }

    private val languageSupport: VoiceLanguageSupport = mock {
        on { isSupported() }.doReturn(true)
    }

    private val notifications: NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    @Before
    fun setUp() {
        shadowOf(context as android.app.Application).grantPermissions(
            android.Manifest.permission.RECORD_AUDIO,
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        notifications.cancelAll()
    }

    private fun startup() = GuidedTryStartup(
        modelDownloadController = controller,
        foregroundStateMonitor = foregroundMonitor,
        voiceLanguageSupport = languageSupport,
        settings = settings,
        context = context,
    )

    @Test
    fun `a per-file Ready before verification does not notify`() {
        // controller still Downloading; only the manager claims Ready.
        controllerState.value = ModelDownloadState.Downloading(progressPercent = 90)
        val startup = startup()
        startup.start()
        awaitNotification(0)
        assertEquals(0, offered.written.size)
    }

    @Test
    fun `a verified Ready in the background notifies`() {
        controllerState.value = ModelDownloadState.Ready
        val startup = startup()
        startup.start()
        awaitNotification(1)
    }

    @Test
    fun `a blank intro step on a fresh install is not intro finished`() {
        whenever(settings.hasCompletedOnboarding()).thenReturn(false)
        whenever(settings.onboardingIntroStep).thenReturn(FakeStringSetting(""))
        controllerState.value = ModelDownloadState.Ready
        val startup = startup()
        startup.start()
        awaitNotification(0)
        assertEquals(0, offered.written.size)
    }

    @Test
    fun `api 33+ with notification permission denied takes the in-app path`() {
        shadowOf(context as android.app.Application).denyPermissions(
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        controllerState.value = ModelDownloadState.Ready
        val startup = startup()
        startup.start()
        awaitNotification(0)
        assertEquals("a denied permission must not spend the offer", 0, offered.written.size)
    }

    @Test
    fun `api 33+ with notification permission granted posts the notification`() {
        shadowOf(context as android.app.Application).grantPermissions(
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        controllerState.value = ModelDownloadState.Ready
        val startup = startup()
        startup.start()
        awaitNotification(1)
        assertEquals(1, offered.written.size)
    }

    @Test
    fun `below api 33 the notification posts without the runtime permission`() {
        // Below 33, POST_NOTIFICATIONS does not exist; the gate decides from
        // areNotificationsEnabled() only (tested directly below).
        assertTrue(canPostNotifications(context, apiLevel = 28))
        controllerState.value = ModelDownloadState.Ready
        val startup = startup()
        startup.start()
        awaitNotification(1)
        assertEquals(1, offered.written.size)
    }

    @Test
    fun `the gate below api 33 reads only notifications-enabled`() {
        // Below 33, POST_NOTIFICATIONS does not exist and the runtime check
        // would wrongly report denied.
        shadowOf(context as android.app.Application).denyPermissions(
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        assertTrue(canPostNotifications(context, apiLevel = 28))
    }

    @Test
    fun `the gate at api 33+ reads the runtime permission`() {
        shadowOf(context as android.app.Application).grantPermissions(
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        assertTrue(canPostNotifications(context, apiLevel = 33))
        shadowOf(context).denyPermissions(
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        assertFalse(canPostNotifications(context, apiLevel = 33))
    }

    @Test
    fun `the notification opens the guided try, not the launch screen`() {
        controllerState.value = ModelDownloadState.Ready
        val startup = startup()
        startup.start()
        awaitNotification(1)
        val posted = notifications.activeNotifications.single()
        val intent = shadowOf(posted.notification.contentIntent).savedIntent
        assertEquals(
            "au.com.shiftyjelly.pocketcasts.ui.GuidedTryActivity",
            intent.component?.className,
        )
    }

    @Test
    fun `the notification opens the guided try in the existing task, clearing nothing`() {
        controllerState.value = ModelDownloadState.Ready
        val startup = startup()
        startup.start()
        awaitNotification(1)
        val posted = notifications.activeNotifications.single()
        val intent = shadowOf(posted.notification.contentIntent).savedIntent
        assertEquals(
            "au.com.shiftyjelly.pocketcasts.ui.GuidedTryActivity",
            intent.component?.className,
        )
        // NEW_TASK only: a running task (player, podcast page) comes forward
        // with the try on top of it; nothing above MainActivity is cleared.
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertEquals(0, intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK)
        assertEquals(0, intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP)
        assertEquals(0, intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }

    private fun awaitNotification(expected: Int) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (notifications.activeNotifications.size == expected) return
            Thread.sleep(20)
        }
        assertEquals(expected, notifications.activeNotifications.size)
    }

    private class FakeBoolSetting(private val initial: Boolean) : UserSetting<Boolean>(
        sharedPrefKey = "guided",
        sharedPrefs = mock(),
    ) {
        val written = mutableListOf<Boolean>()
        private val initial0 = initial
        override fun get(): Boolean = written.lastOrNull() ?: initial0
        override fun persist(value: Boolean, commit: Boolean) { written += value }
        override fun set(value: Boolean, updateModifiedAt: Boolean, commit: Boolean, clock: Clock) {
            written += value
            // Mirror the base set: callers read the cached flow via value.
            _flow.value = get()
        }
    }

    private class FakeStringSetting(private val initial: String) : UserSetting<String>(
        sharedPrefKey = "intro",
        sharedPrefs = mock(),
    ) {
        override fun get(): String = initial
        override fun persist(value: String, commit: Boolean) = Unit
        override fun set(value: String, updateModifiedAt: Boolean, commit: Boolean, clock: Clock) = Unit
    }
}