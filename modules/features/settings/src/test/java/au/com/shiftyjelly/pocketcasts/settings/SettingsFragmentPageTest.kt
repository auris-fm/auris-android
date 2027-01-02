package au.com.shiftyjelly.pocketcasts.settings

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import au.com.shiftyjelly.pocketcasts.compose.AppTheme
import au.com.shiftyjelly.pocketcasts.models.type.SignInState
import au.com.shiftyjelly.pocketcasts.ui.theme.Theme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SettingsFragmentPageTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun `a signed out account sees no Plus upsell row`() {
        setContent(SignInState.SignedOut)

        composeTestRule.onNodeWithText("General").assertExists()
        assertEquals(
            0,
            composeTestRule.onAllNodesWithText("Pocket Casts Plus").fetchSemanticsNodes().size,
        )
    }

    @Test
    fun `a signed in account without a subscription sees no Plus upsell row`() {
        setContent(SignInState.SignedIn(email = "someone@example.com", subscription = null))

        composeTestRule.onNodeWithText("General").assertExists()
        assertEquals(
            0,
            composeTestRule.onAllNodesWithText("Pocket Casts Plus").fetchSemanticsNodes().size,
        )
    }

    private fun setContent(signInState: SignInState) {
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                SettingsFragmentPage(
                    signInState = signInState,
                    isDebug = false,
                    isUnrestrictedBattery = true,
                    bottomInset = 0.dp,
                    onBackPress = {},
                    openFragment = {},
                    termsHoldOutdated = false,
                    onShowTermsNotice = {},
                )
            }
        }
    }
}
