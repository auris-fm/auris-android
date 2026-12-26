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
 * The progress bar's segments follow the step count and the step the fraction stands for; the
 * chrome names the app and says "Step N of 5".
 */
@RunWith(RobolectricTestRunner::class)
class SetupChromeTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun `each step fills its own segment`() {
        assertEquals(1, setupFilledSegments(fraction = 1.0 / 5, stepCount = 5))
        assertEquals(3, setupFilledSegments(fraction = 3.0 / 5, stepCount = 5))
        assertEquals(5, setupFilledSegments(fraction = 1.0, stepCount = 5))
    }

    @Test
    fun `the segments follow the step count not a fixed five`() {
        assertEquals(2, setupFilledSegments(fraction = 0.5, stepCount = 4))
        assertEquals(1, setupFilledSegments(fraction = 1.0 / 3, stepCount = 3))
    }

    @Test
    fun `the chrome shows the app name and the step number out of five`() {
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                SetupChrome(stepNumber = 3, stepCount = 5) {}
            }
        }

        composeTestRule.onNodeWithText("Auris").assertExists()
        composeTestRule.onNodeWithText("Step 3 of 5").assertExists()
    }
}
