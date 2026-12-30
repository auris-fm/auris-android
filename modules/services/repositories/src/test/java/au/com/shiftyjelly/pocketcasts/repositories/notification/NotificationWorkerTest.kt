package au.com.shiftyjelly.pocketcasts.repositories.notification

import android.Manifest
import android.app.Application
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import au.com.shiftyjelly.pocketcasts.deeplink.AppOpenDeepLink
import au.com.shiftyjelly.pocketcasts.models.type.SignInState
import au.com.shiftyjelly.pocketcasts.models.type.Subscription
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.UserSetting
import au.com.shiftyjelly.pocketcasts.repositories.podcast.SuggestedFoldersManager
import au.com.shiftyjelly.pocketcasts.repositories.user.UserManager
import io.reactivex.Flowable
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The entitlement grants every Plus feature, so neither upsell notification is
 * ever posted: the worker runs its real `doWork` path for both and must stop
 * before posting.
 *
 * A reverted subscription check (`PlusUpsell` gated by
 * `isSignedInAsPlus`) schedules for the signed-in loading state stubbed here
 * and reaches `notify`, which fails this test.
 */
@Config(manifest = Config.NONE)
@RunWith(RobolectricTestRunner::class)
class NotificationWorkerTest {

    private val context: Application = RuntimeEnvironment.getApplication()
    private val settings = mock<Settings>()
    private val notificationHelper = mock<NotificationHelper>()
    private val notificationManager = mock<NotificationManager>()
    private val suggestedFoldersManager = mock<SuggestedFoldersManager>()
    private val userManager = mock<UserManager>()

    @Before
    fun setUp() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        whenever(settings.dailyRemindersNotification).thenReturn(boolSetting("dailyRemindersNotification"))
        whenever(settings.offersNotification).thenReturn(boolSetting("offersNotification"))

        // The first emission is the sign-in cold path before the subscription
        // resolves; a reverted subscription check schedules for exactly that
        // window, and the current code must not.
        whenever(userManager.getSignInState()).thenReturn(
            Flowable.just(
                SignInState.SignedIn(email = "someone@example.com", subscription = null),
                SignInState.SignedIn(email = "someone@example.com", subscription = Subscription.PlusPreview),
            ),
        )
        runBlocking { whenever(notificationManager.hasUserInteractedWithFeature(any())).thenReturn(false) }
    }

    private fun boolSetting(key: String) = UserSetting.BoolPref(
        sharedPrefKey = key,
        defaultValue = true,
        sharedPrefs = context.getSharedPreferences("test-settings", android.content.Context.MODE_PRIVATE),
    )

    private fun runWorker(type: NotificationType): ListenableWorker.Result {
        val input = Data.Builder()
            .putString(NotificationWorker.SUBCATEGORY, type.subcategory)
            .build()
        val factory = object : WorkerFactory() {
            override fun createWorker(
                appContext: android.content.Context,
                workerClassName: String,
                workerParameters: WorkerParameters,
            ): ListenableWorker = NotificationWorker(
                context = appContext,
                params = workerParameters,
                settings = settings,
                notificationHelper = notificationHelper,
                notificationManager = notificationManager,
                suggestedFoldersManager = suggestedFoldersManager,
                userManager = userManager,
            )
        }
        val worker = TestListenableWorkerBuilder<NotificationWorker>(context)
            .setInputData(input)
            .setWorkerFactory(factory)
            .build()
        return runBlocking { worker.doWork() }
    }

    @Test
    fun `the plus upsell notification is never posted`() {
        val result = runWorker(OnboardingNotificationType.PlusUpsell)

        assertEquals(ListenableWorker.Result.failure(), result)
        verifyNoInteractions(notificationHelper)
        runBlocking { verify(notificationManager, org.mockito.kotlin.never()).updateNotificationSent(any()) }
    }

    @Test
    fun `the upgrade now notification is never posted`() {
        val result = runWorker(OffersNotificationType.UpgradeNow)

        assertEquals(ListenableWorker.Result.failure(), result)
        verifyNoInteractions(notificationHelper)
        runBlocking { verify(notificationManager, org.mockito.kotlin.never()).updateNotificationSent(any()) }
    }

    @Test
    fun `the plus upsell notification opens the app`() {
        assertTrue(OnboardingNotificationType.PlusUpsell.toIntent(context).filterEquals(AppOpenDeepLink.toIntent(context)))
    }

    @Test
    fun `the upgrade now notification opens the app`() {
        assertTrue(OffersNotificationType.UpgradeNow.toIntent(context).filterEquals(AppOpenDeepLink.toIntent(context)))
    }
}
