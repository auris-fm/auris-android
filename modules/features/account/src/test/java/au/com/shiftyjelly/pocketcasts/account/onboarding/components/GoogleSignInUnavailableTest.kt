package au.com.shiftyjelly.pocketcasts.account.onboarding.components

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.platform.app.InstrumentationRegistry
import au.com.shiftyjelly.pocketcasts.compose.AppTheme
import au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingFlow
import au.com.shiftyjelly.pocketcasts.ui.theme.Theme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import au.com.shiftyjelly.pocketcasts.localization.R as LR

/**
 * When Google sign-in is not configured in this build (a local or staging build without the
 * Google client ID secret), the Continue with Google button stays visible on the setup account
 * step, disabled, with a note saying it is unavailable — it must not silently vanish.
 */
@RunWith(RobolectricTestRunner::class)
class GoogleSignInUnavailableTest {
    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `an unconfigured build still shows the Google button with an unavailable note`() {
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                ContinueWithGoogleButton(
                    flow = OnboardingFlow.InitialOnboarding,
                    filled = true,
                    includePadding = false,
                    onComplete = { _, _ -> },
                )
            }
        }

        composeTestRule.onNodeWithText(
            composeTestRule.activity.getString(LR.string.onboarding_continue_with_google),
        ).assertExists()
        composeTestRule.onNodeWithText(
            composeTestRule.activity.getString(LR.string.onboarding_continue_with_google_unavailable),
        ).assertExists()
    }
}
