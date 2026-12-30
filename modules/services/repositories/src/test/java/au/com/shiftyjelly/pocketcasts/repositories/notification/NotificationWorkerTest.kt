package au.com.shiftyjelly.pocketcasts.repositories.notification

import android.app.Application
import androidx.work.WorkerParameters
import au.com.shiftyjelly.pocketcasts.deeplink.AppOpenDeepLink
import au.com.shiftyjelly.pocketcasts.models.type.SignInState
import au.com.shiftyjelly.pocketcasts.models.type.Subscription
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.repositories.podcast.SuggestedFoldersManager
import au.com.shiftyjelly.pocketcasts.repositories.user.UserManager
import io.reactivex.Flowable
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The entitlement grants every Plus feature, so neither upsell notification is
 * ever scheduled and neither opens an upsell: both intents open the app. This
 * fails if the "always false" branch in [NotificationWorker.shouldSchedule] is
 * reverted to a subscription check.
 */
@Config(manifest = Config.NONE)
@RunWith(RobolectricTestRunner::class)
class NotificationWorkerTest {

    private val context = RuntimeEnvironment.getApplication()
    private val settings = mock<Settings>()
    private val notificationHelper = mock<NotificationHelper>()
    private val notificationManager = mock<NotificationManager>()
    private val suggestedFoldersManager = mock<SuggestedFoldersManager>()
    private val userManager = mock<UserManager>()

    @Before
    fun setUp() {
        // The first emission is the sign-in cold path before the subscription
        // resolves; a reverted subscription check schedules for exactly that
        // window, and the current code must not.
        whenever(userManager.getSignInState())
            .thenReturn(
                Flowable.just(
                    SignInState.SignedIn(email = "someone@example.com", subscription = null),
                    SignInState.SignedIn(email = "someone@example.com", subscription = Subscription.PlusPreview),
                ),
            )
    }

    private fun worker() = NotificationWorker(
        context = context,
        params = mock<WorkerParameters>(),
        settings = settings,
        notificationHelper = notificationHelper,
        notificationManager = notificationManager,
        suggestedFoldersManager = suggestedFoldersManager,
        userManager = userManager,
    )

    @Test
    fun `the plus upsell notification is never scheduled`() = runBlocking {
        assertFalse(worker().shouldSchedule(OnboardingNotificationType.PlusUpsell))
    }

    @Test
    fun `the upgrade now notification is never scheduled`() = runBlocking {
        assertFalse(worker().shouldSchedule(OffersNotificationType.UpgradeNow))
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
