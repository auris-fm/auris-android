package au.com.shiftyjelly.pocketcasts.account.onboarding.components

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import au.com.shiftyjelly.pocketcasts.compose.AppTheme
import au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingFlow
import au.com.shiftyjelly.pocketcasts.ui.theme.Theme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import au.com.shiftyjelly.pocketcasts.localization.R as LR

/**
 * When Google sign-in is not configured in this build (a local or staging build without the
 * Google client ID secret), the Continue with Google button stays visible on the setup account
 * step, disabled, with a note saying it is unavailable — it must not silently vanish.
 *
 * The routing is driven on [GoogleSignInAvailability] directly rather than through
 * [ContinueWithGoogleButton]: the shipped client ID is a compile-time constant and Robolectric
 * never has Play Services, so neither condition can be varied through the public composable.
 * Either condition alone makes the button unavailable; the note is the device wording
 * (docs/specs/accounts.md#apps).
 */
@RunWith(RobolectricTestRunner::class)
class GoogleSignInAvailabilityTest {
    @Test
    fun `a build without a client id shows the unavailable button`() {
        assertEquals(GoogleSignInAvailability.UNAVAILABLE, googleSignInAvailability(configured = false, playServicesAvailable = true))
    }

    @Test
    fun `a build without a client id shows the unavailable button even without play services`() {
        // The build reason wins: without a client ID the note is truthful regardless of device.
        assertEquals(GoogleSignInAvailability.UNAVAILABLE, googleSignInAvailability(configured = false, playServicesAvailable = false))
    }

    @Test
    fun `a configured build still shows the button without play services`() {
        // The button stays, disabled with the device note: the same wording is truthful for both
        // reasons it cannot work (docs/specs/accounts.md#apps).
        assertEquals(GoogleSignInAvailability.UNAVAILABLE, googleSignInAvailability(configured = true, playServicesAvailable = false))
    }

    @Test
    fun `a configured build with play services enables the button`() {
        assertEquals(GoogleSignInAvailability.ENABLED, googleSignInAvailability(configured = true, playServicesAvailable = true))
    }
}

/**
 * The disabled button itself: the label and the unavailable note are on screen, and the button
 * is genuinely disabled for accessibility (TalkBack announces it as unavailable), not merely
 * dimmed. Both visual forms share their composables with the enabled paths, so they cannot
 * drift apart.
 */
@RunWith(RobolectricTestRunner::class)
class GoogleSignInUnavailableButtonTest {
    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `filled disabled button shows label and note and is not enabled`() {
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                GoogleSignInButtonFor(
                    availability = GoogleSignInAvailability.UNAVAILABLE,
                    activity = composeTestRule.activity,
                    flow = OnboardingFlow.InitialOnboarding,
                    filled = true,
                    includePadding = false,
                    onComplete = { _, _ -> },
                    label = composeTestRule.activity.getString(LR.string.onboarding_continue_with_google),
                )
            }
        }

        val label = composeTestRule.activity.getString(LR.string.onboarding_continue_with_google)
        val note = composeTestRule.activity.getString(LR.string.onboarding_continue_with_google_unavailable)
        composeTestRule.onNodeWithText(label).assertIsDisplayed()
        composeTestRule.onNodeWithText(label).assertIsNotEnabled()
        composeTestRule.onNodeWithText(note).assertIsDisplayed()
    }

    @Test
    fun `outlined disabled button shows label and note and is not enabled`() {
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                GoogleSignInButtonFor(
                    availability = GoogleSignInAvailability.UNAVAILABLE,
                    activity = composeTestRule.activity,
                    flow = OnboardingFlow.InitialOnboarding,
                    filled = false,
                    includePadding = false,
                    onComplete = { _, _ -> },
                    label = composeTestRule.activity.getString(LR.string.onboarding_continue_with_google),
                )
            }
        }

        val label = composeTestRule.activity.getString(LR.string.onboarding_continue_with_google)
        val note = composeTestRule.activity.getString(LR.string.onboarding_continue_with_google_unavailable)
        composeTestRule.onNodeWithText(label).assertIsDisplayed()
        composeTestRule.onNodeWithText(label).assertIsNotEnabled()
        composeTestRule.onNodeWithText(note).assertIsDisplayed()
    }

    @Test
    fun `the disabled button keeps the caller's label`() {
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                GoogleSignInButtonFor(
                    availability = GoogleSignInAvailability.UNAVAILABLE,
                    activity = composeTestRule.activity,
                    flow = OnboardingFlow.InitialOnboarding,
                    filled = true,
                    includePadding = false,
                    onComplete = { _, _ -> },
                    label = "Sign up with Google",
                )
            }
        }

        composeTestRule.onNodeWithText("Sign up with Google").assertIsDisplayed()
        composeTestRule.onNodeWithText("Sign up with Google").assertIsNotEnabled()
    }

    @Test
    fun `the note takes the button's 16dp horizontal inset when include padding is on`() {
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                GoogleSignInButtonFor(
                    availability = GoogleSignInAvailability.UNAVAILABLE,
                    activity = composeTestRule.activity,
                    flow = OnboardingFlow.InitialOnboarding,
                    filled = false,
                    includePadding = true,
                    onComplete = { _, _ -> },
                    label = composeTestRule.activity.getString(LR.string.onboarding_continue_with_google),
                )
            }
        }

        val rootWidth = composeTestRule.onRoot().fetchSemanticsNode().boundsInRoot.width
        val note = composeTestRule.onNodeWithText("Google sign-in isn\u2019t available on this device.").fetchSemanticsNode().boundsInRoot
        val density = composeTestRule.activity.resources.displayMetrics.density
        assertEquals("note inset from the left edge by 16dp", 16f * density, note.left, 1f)
        assertEquals("note inset from the right edge by 16dp", 16f * density, rootWidth - note.right, 1f)
    }
}

/**
 * A device without Play Services (Robolectric's condition) takes the same disabled path as an
 * unconfigured build: the button stays, with the device note.
 */
@RunWith(RobolectricTestRunner::class)
class GoogleSignInButtonPlayServicesMissingTest {
    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `a device without play services shows the disabled button with the device note`() {
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                GoogleSignInButtonFor(
                    availability = GoogleSignInAvailability.UNAVAILABLE,
                    activity = composeTestRule.activity,
                    flow = OnboardingFlow.InitialOnboarding,
                    filled = true,
                    includePadding = false,
                    onComplete = { _, _ -> },
                    label = "Continue with Google",
                )
            }
        }

        composeTestRule.onNodeWithText("Continue with Google").assertIsDisplayed()
        composeTestRule.onNodeWithText("Google sign-in isn\u2019t available on this device.").assertIsDisplayed()
    }
}
