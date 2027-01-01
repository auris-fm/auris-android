package au.com.shiftyjelly.pocketcasts.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import au.com.shiftyjelly.pocketcasts.compose.AppTheme
import au.com.shiftyjelly.pocketcasts.settings.viewmodel.FeedbackViewModel
import au.com.shiftyjelly.pocketcasts.ui.theme.Theme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class FeedbackPageTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    private val clicks = mutableListOf<String>()
    private var sends = 0
    private var closed = 0

    private val placeholder =
        "Your message, the app's diagnostic log, your Auris account ID if you're signed in, app version and device details are sent to the Auris team and read with the help of AI. We read every message, but can't promise a reply."

    @Test
    fun `shows the title, the consent placeholder and a disabled Send button`() {
        setContent(FeedbackViewModel.State())

        composeTestRule.onNodeWithText("Send feedback").assertExists()
        composeTestRule.onNodeWithText(placeholder).assertExists()
        composeTestRule.onNodeWithText("Send").assertIsNotEnabled()
    }

    @Test
    fun `a typed message enables Send and tapping it sends`() {
        setContent(FeedbackViewModel.State())

        composeTestRule.onNodeWithText(placeholder).performTextInput("The player stops")
        composeTestRule.onNodeWithText("Send").assertIsEnabled().performClick()

        assertEquals(1, sends)
    }

    @Test
    fun `Send stays disabled for a blank message`() {
        setContent(FeedbackViewModel.State(message = "   "))

        composeTestRule.onNodeWithText("Send").assertIsNotEnabled()
    }

    @Test
    fun `an unavailable build shows the note and keeps Send off`() {
        setContent(FeedbackViewModel.State(message = "The player stops", unavailable = true))

        composeTestRule.onNodeWithText("Feedback isn't available in this build.").assertExists()
        composeTestRule.onNodeWithText("Send").assertIsNotEnabled()
    }

    @Test
    fun `a refused report keeps the message and shows the failure line`() {
        setContent(FeedbackViewModel.State(message = "The player stops", failed = true))

        composeTestRule.onNodeWithText("The player stops").assertTextContains("The player stops")
        composeTestRule.onNodeWithText("Your feedback could not be sent. Please try again.").assertExists()
    }

    @Test
    fun `an accepted report closes the form`() {
        setContent(FeedbackViewModel.State(message = "The player stops", sent = true))

        composeTestRule.waitForIdle()

        assertTrue(closed > 0)
    }

    @Test
    fun `navigates back from the toolbar`() {
        setContent(FeedbackViewModel.State())

        composeTestRule.onNodeWithContentDescription("Back").performClick()

        assertEquals(listOf("back"), clicks)
    }

    private fun setContent(initial: FeedbackViewModel.State) {
        composeTestRule.setContent {
            var state by remember { mutableStateOf(initial) }
            AppTheme(Theme.ThemeType.LIGHT) {
                FeedbackPage(
                    state = state,
                    onMessageChange = { state = state.copy(message = it) },
                    onSend = { sends++ },
                    onGoBack = { clicks += "back" },
                    onAccept = { closed++ },
                )
            }
        }
    }
}
