package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import au.com.shiftyjelly.pocketcasts.compose.AppTheme
import au.com.shiftyjelly.pocketcasts.ui.theme.Theme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Step 4 is the optional account: the design's "Sign in to ask" with the example question, the
 * guest line and the terms line above the sign-in choices. Email opens the code sign-in; guest
 * opens the player.
 */
@RunWith(RobolectricTestRunner::class)
class SetupAccountStepTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun `the account step shows the sign-in to ask screen`() {
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                SetupAccountStep(
                    googleSignIn = {},
                    onContinueWithEmail = {},
                    onContinueAsGuest = {},
                )
            }
        }

        composeTestRule.onNodeWithText("Sign in to ask").assertExists()
        composeTestRule.onNodeWithText("Ask about what you just heard without reaching for your phone.").assertExists()
        composeTestRule.onNodeWithText("\u201CHow long does a habit take to stick?\u201D").assertExists()
        composeTestRule.onNodeWithText("You can still listen and use voice playback controls without an account.").assertExists()
        composeTestRule.onNodeWithText("Continue as guest").assertExists()
    }

    @Test
    fun `the age notice names age, account creation and the agreements`() {
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                SetupAccountStep(
                    googleSignIn = {},
                    onContinueWithEmail = {},
                    onContinueAsGuest = {},
                )
            }
        }

        // One wording for every device, Google available or not: Robolectric has no Play
        // Services, and the line still reads the same because the notice stays valid — the
        // disabled Google button keeps its device note.
        composeTestRule.onNodeWithText(
            "You must be 18 or older to sign in. If you\u2019re new, continuing with Google or email creates an account and means you agree to our Terms of Service and Privacy Policy.",
            substring = true,
        ).assertExists()
    }

    @Test
    fun `email opens the code sign-in and guest opens the player`() {
        var emailOpened = false
        var guestOpened = false
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                SetupAccountStep(
                    googleSignIn = {},
                    onContinueWithEmail = { emailOpened = true },
                    onContinueAsGuest = { guestOpened = true },
                )
            }
        }

        assertFalse(emailOpened)
        assertFalse(guestOpened)

        composeTestRule.onNodeWithText("Continue with email").performClick()
        assertTrue(emailOpened)

        composeTestRule.onNodeWithText("Continue as guest").performClick()
        assertTrue(guestOpened)
    }
}
