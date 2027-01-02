package au.com.shiftyjelly.pocketcasts.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.repositories.notification.NotificationOpenReceiverActivity
import au.com.shiftyjelly.pocketcasts.repositories.playback.AppLifecycleProvider
import au.com.shiftyjelly.pocketcasts.repositories.sync.EXTRA_OPEN_TERMS_NOTICE
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsAcceptanceGate
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsHoldActionSignal
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsHoldNotification
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsNoticeOpener
import au.com.shiftyjelly.pocketcasts.voicecontrol.foreground.ForegroundStateMonitor
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * The app-lifetime decision for a held action (docs/specs/accounts.md, After "Not now"): the
 * collector lives OUTSIDE any activity — exactly when the activity is stopped, in the
 * background, the notification must still post — so this test drives the handler directly:
 * background posts the one notification, foreground asks the opener, the gate's current value
 * decides, and the notification's tap restores an intent that re-opens the notice.
 */
@RunWith(RobolectricTestRunner::class)
@HiltAndroidTest
@Config(application = dagger.hilt.android.testing.HiltTestApplication::class, sdk = [35])
class TermsHoldActionHandlerTest {
    @get:Rule val hiltRule = dagger.hilt.android.testing.HiltAndroidRule(this)

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val outdated = MutableStateFlow(false)
    private val foreground = MutableStateFlow(false)
    private val signal = TermsHoldActionSignal()
    private val opener = TermsNoticeOpener()
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val openedRequests = mutableListOf<Unit>()

    private val gate: TermsAcceptanceGate = mock()
    private val monitor = ForegroundStateMonitor(
        appLifecycleProvider = object : AppLifecycleProvider {
            override val isInForeground: StateFlow<Boolean> = foreground
        },
        scope = CoroutineScope(Dispatchers.Unconfined),
    )

    @Before
    fun setUp() {
        whenever(gate.outdated).thenReturn(outdated as StateFlow<Boolean>)
        scope.launch {
            opener.requests.collect { openedRequests += Unit }
        }
    }

    private fun handler() = TermsHoldActionHandler(
        signal = signal,
        termsAcceptanceGate = gate,
        foregroundStateMonitor = monitor,
        termsHoldNotification = TermsHoldNotification(context),
        termsNoticeOpener = opener,
        context = context,
    )

    @Test
    fun `a held action with the app in the background posts the notification even with no activity`() {
        // No activity anywhere: the process lives only for voice or sync — the collector the
        // old design put inside MainActivity would be stopped here. The app-lifetime handler
        // is not.
        Shadows.shadowOf(context as android.app.Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val handler = handler()
        handler.start(scope)
        outdated.value = true
        foreground.value = false

        signal.request()
        runBlocking { kotlinx.coroutines.delay(0) }

        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val posted = notificationManager.activeNotifications.any {
            it.id == Settings.NotificationId.TERMS_HOLD.value
        }
        assertTrue("the background hold must post its notification", posted)
        assertEquals(0, openedRequests.size)
    }

    @Test
    fun `a held action in the foreground asks the opener instead of posting`() {
        Shadows.shadowOf(context as android.app.Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val handler = handler()
        handler.start(scope)
        outdated.value = true
        foreground.value = true

        signal.request()
        runBlocking { kotlinx.coroutines.delay(0) }

        assertEquals(1, openedRequests.size)
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        assertNull(notificationManager.activeNotifications.firstOrNull { it.id == Settings.NotificationId.TERMS_HOLD.value })
    }

    @Test
    fun `a stale signal - one the gate no longer backs - does nothing`() {
        Shadows.shadowOf(context as android.app.Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val handler = handler()
        handler.start(scope)
        foreground.value = false

        signal.request()
        runBlocking { kotlinx.coroutines.delay(0) }

        assertEquals(0, openedRequests.size)
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        assertNull(notificationManager.activeNotifications.firstOrNull { it.id == Settings.NotificationId.TERMS_HOLD.value })
    }

    @Test
    fun `the notification's tap restores an intent that re-opens the notice`() {
        val handler = handler()
        val original = handler.openNoticeIntent()
        assertTrue(original.hasExtra(EXTRA_OPEN_TERMS_NOTICE))

        // The relay copies the action and extras, and MainActivity's
        // maybeOpenTermsNotice reads the extra back off the restored intent.
        val relayed = NotificationOpenReceiverActivity.toDeeplinkIntentRelay(context, original)
        assertEquals(TermsHoldActionHandler.ACTION_OPEN_TERMS_NOTICE, relayed.action)
        val restored = NotificationOpenReceiverActivity.restoreOriginalIntent(relayed, context)
        assertNotNull(restored)
        assertEquals(TermsHoldActionHandler.ACTION_OPEN_TERMS_NOTICE, restored!!.action)
        assertTrue(restored.getBooleanExtra(EXTRA_OPEN_TERMS_NOTICE, false))
    }
}
