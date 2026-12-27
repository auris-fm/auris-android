package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import au.com.shiftyjelly.pocketcasts.compose.AppTheme
import au.com.shiftyjelly.pocketcasts.ui.theme.Theme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The progress bar's fill follows the step the fraction stands for; the chrome names the app and
 * says "Step N of M".
 */
@RunWith(RobolectricTestRunner::class)
class SetupChromeTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun `each step fills its own share of the bar`() {
        assertEquals(0.25, setupFillFraction(stepNumber = 1, stepCount = 4), 1e-9)
        assertEquals(0.75, setupFillFraction(stepNumber = 3, stepCount = 4), 1e-9)
        assertEquals(1.0, setupFillFraction(stepNumber = 4, stepCount = 4), 1e-9)
        assertEquals(0.0, setupFillFraction(stepNumber = 0, stepCount = 4), 1e-9)
    }

    @Test
    fun `the chrome shows the app name and the step number out of five`() {
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                SetupChrome(stepNumber = 3, stepCount = 5, eyebrow = "03 · Wake word") {}
            }
        }

        composeTestRule.onNodeWithText("Auris").assertExists()
        composeTestRule.onNodeWithText("Step 3 of 5").assertExists()
    }
}
