package au.com.shiftyjelly.pocketcasts.account

import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.account.onboarding.OnboardingActivity
import au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingFlow
import com.google.firebase.FirebaseApp
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * The entitlement grants every Plus feature, so `OnboardingActivity` must
 * refuse a paywall-only flow outright (finish immediately) while a non-paywall
 * flow still opens.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltAndroidTest
@RunWith(RobolectricTestRunner::class)
@Config(application = HiltTestApplication::class, sdk = [35])
class OnboardingActivityPaywallRefusalTest {
    @get:Rule val hiltRule = HiltAndroidRule(this)

    private val mainDispatcher = UnconfinedTestDispatcher()
    private val controllers = mutableListOf<ActivityController<OnboardingActivity>>()

    private fun buildActivity(flow: OnboardingFlow): OnboardingActivity {
        val context = ApplicationProvider.getApplicationContext<android.app.Application>()
        val intent = Intent(context, OnboardingActivity::class.java).putExtra("analytics_flow", flow)
        val controller = Robolectric.buildActivity(OnboardingActivity::class.java, intent)
        controllers.add(controller)
        return controller.setup().get()
    }

    @Before
    fun setUp() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        FirebaseApp.initializeApp(app)
        @Suppress("DEPRECATION")
        android.provider.Settings.Secure.putString(
            app.contentResolver,
            android.provider.Settings.System.ANDROID_ID,
            "testdev1",
        )
        Dispatchers.setMain(mainDispatcher)
        hiltRule.inject()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        controllers.forEach { it.destroy() }
    }

    @Test
    fun `a paywall only flow is refused outright`() {
        val activity = buildActivity(OnboardingFlow.Upsell(au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingUpgradeSource.UNKNOWN))

        assertTrue(activity.isFinishing)
    }

    @Test
    fun `a non paywall flow still opens`() {
        val activity = buildActivity(OnboardingFlow.Welcome)

        assertFalse(activity.isFinishing)
    }
}
