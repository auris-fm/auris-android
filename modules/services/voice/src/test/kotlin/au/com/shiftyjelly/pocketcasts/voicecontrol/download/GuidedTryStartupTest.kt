package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.UserSetting
import au.com.shiftyjelly.pocketcasts.voicecontrol.foreground.ForegroundStateMonitor
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import au.com.shiftyjelly.pocketcasts.voicecontrol.service.awaitWedgeGuarded
import java.time.Clock
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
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
 * the verified-Ready state that includes the translation model (watching the
 * manager state instead notified while voice was still blocked). The
 * notification only says voice is ready: it spends NOTHING, and its tap opens
 * the app, not the guided try — the sheet comes only at the next playback
 * start over the player (spec onboarding.md l73).
 */
@RunWith(RobolectricTestRunner::class)
class GuidedTryStartupTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val controllerState = MutableStateFlow<ModelDownloadState>(ModelDownloadState.NotStarted)
    private val controller: ModelDownloadController = mock {
        on { state }.doReturn(controllerState as StateFlow<ModelDownloadState>)
    }

    private val foreground = MutableStateFlow(false)
    private val foregroundMonitor: ForegroundStateMonitor = mock {
        on { isInForeground }.doReturn(foreground as StateFlow<Boolean>)
    }

    private val offered = FakeBoolSetting(false)
    private val notified = FakeBoolSetting(false)
    private val settings: Settings = mock {
        on { hasCompletedOnboarding() }.doReturn(true)
        on { onboardingGuidedTryOffered }.doReturn(offered)
        on { onboardingGuidedTryVoiceReadyNotified }.doReturn(notified)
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

    /**
     * The executor the test's [GuidedTryStartup] instances run on, shut down after each test.
     *
     * The startup's internal scope is never cancelled (production runs it for the application's
     * life), so a Default dispatcher let its collector outlive the test: Robolectric tore the
     * sandbox down, the next emission called checkSelfPermission on a dead activityThread and threw
     * `NullPointerException: ... activityThread is null` on a worker thread. coroutines-test then
     * reported it into whichever `runTest` came next (UncaughtExceptionsBeforeTest).
     *
     * After each test the dispatcher is closed and the executor awaited, so a collector body still
     * running when the test ends finishes before the sandbox is torn down. Resumptions after
     * shutdown are rejected and the coroutine is cancelled; the collect body has no catch, so it
     * cannot run again.
     */
    private val executor = Executors.newSingleThreadExecutor()
    private val ownedDispatcher = executor.asCoroutineDispatcher()

    @After
    fun stopOwnedDispatcher() {
        ownedDispatcher.close()
        assertTrue(
            "the collector finished before the sandbox tore down",
            executor.awaitTermination(5, TimeUnit.SECONDS),
        )
    }

    private fun startup(dispatcher: CoroutineDispatcher = ownedDispatcher) = GuidedTryStartup(
        modelDownloadController = controller,
        foregroundStateMonitor = foregroundMonitor,
        voiceLanguageSupport = languageSupport,
        guidedTryObserver = GuidedTryObserver(),
        settings = settings,
        context = context,
        dispatcher = dispatcher,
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
    fun `a fresh install before onboarding completes is not offered`() {
        whenever(settings.hasCompletedOnboarding()).thenReturn(false)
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
        assertEquals("posting the notification must not spend the offer", 0, offered.written.size)
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun `a process restart does not post the notification again`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        controllerState.value = ModelDownloadState.Ready
        startup(dispatcher).start()
        advanceUntilIdle()
        assertEquals(1, notifications.activeNotifications.size)
        // A fresh process: new instances, same persisted settings.
        notifications.cancelAll()
        startup(dispatcher).start()
        controllerState.value = ModelDownloadState.Downloading(progressPercent = 10)
        controllerState.value = ModelDownloadState.Ready
        advanceUntilIdle()
        assertEquals("the notification posts once, across process restarts", 0, notifications.activeNotifications.size)
    }

    @Test
    fun `a re-emitted Ready does not post twice`() {
        controllerState.value = ModelDownloadState.Ready
        val startup = startup()
        startup.start()
        awaitNotification(1)
        controllerState.value = ModelDownloadState.Downloading(progressPercent = 10)
        controllerState.value = ModelDownloadState.Ready
        awaitNotification(1)
    }

    @Test
    fun `the gate at api 33+ reads the runtime permission`() {
        shadowOf(context as android.app.Application).grantPermissions(
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        assertTrue(canPostNotifications(context))
        shadowOf(context).denyPermissions(
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        assertFalse(canPostNotifications(context))
    }

    @Test
    fun `the notification opens the app, not the guided try`() {
        controllerState.value = ModelDownloadState.Ready
        val startup = startup()
        startup.start()
        awaitNotification(1)
        val posted = notifications.activeNotifications.single()
        val intent = shadowOf(posted.notification.contentIntent).savedIntent
        assertEquals(
            "the tap opens the app; the sheet comes only at a playback start",
            "au.com.shiftyjelly.pocketcasts.ui.MainActivity",
            intent.component?.className,
        )
    }

    @Test
    fun `the notification opens the app in the existing task, clearing nothing`() {
        controllerState.value = ModelDownloadState.Ready
        val startup = startup()
        startup.start()
        awaitNotification(1)
        val posted = notifications.activeNotifications.single()
        val intent = shadowOf(posted.notification.contentIntent).savedIntent
        assertEquals(
            "au.com.shiftyjelly.pocketcasts.ui.MainActivity",
            intent.component?.className,
        )
        // NEW_TASK only: a running task (player, podcast page) comes forward
        // where it was; nothing above MainActivity is cleared.
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertEquals(0, intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK)
        assertEquals(0, intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP)
        assertEquals(0, intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }

    private fun awaitNotification(expected: Int) {
        awaitWedgeGuarded(
            "the notification to reach $expected active notification(s)",
            detail = { "active=${notifications.activeNotifications.size}" },
        ) { notifications.activeNotifications.size == expected }
    }

    private class FakeBoolSetting(private val initial: Boolean) :
        UserSetting<Boolean>(
            sharedPrefKey = "guided",
            sharedPrefs = mock(),
        ) {
        val written = mutableListOf<Boolean>()
        private val initial0 = initial
        override fun get(): Boolean = written.lastOrNull() ?: initial0
        override fun persist(value: Boolean, commit: Boolean) {
            written += value
        }
        override fun set(value: Boolean, updateModifiedAt: Boolean, commit: Boolean, clock: Clock) {
            written += value
            // Mirror the base set: callers read the cached flow via value.
            _flow.value = get()
        }
    }

    private class FakeStringSetting(private val initial: String) :
        UserSetting<String>(
            sharedPrefKey = "intro",
            sharedPrefs = mock(),
        ) {
        override fun get(): String = initial
        override fun persist(value: String, commit: Boolean) = Unit
        override fun set(value: String, updateModifiedAt: Boolean, commit: Boolean, clock: Clock) = Unit
    }
}
