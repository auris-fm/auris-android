package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import au.com.shiftyjelly.pocketcasts.compose.AppTheme
import au.com.shiftyjelly.pocketcasts.ui.theme.Theme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Step 3 shows the wave while it listens (onboarding.md: "The screen shows a wave while it
 * listens") and takes it away once the name is heard.
 */
@RunWith(RobolectricTestRunner::class)
class SetupWakeWordStepTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun `no wave while step 3 listens`() {
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                SetupWakeWordStep(
                    externalMicrophoneName = "AirPods",
                    didHearYou = false,
                    retryHintShown = false,
                    showsListeningWave = false,
                    downloadReady = true,
                    downloadPercent = null,
                    micLevel = 0f,
                    onContinue = {},
                )
            }
        }

        composeTestRule.onNodeWithTag(SETUP_LISTENING_WAVE_TEST_TAG).assertDoesNotExist()
        composeTestRule.onNodeWithText("“Auris”").assertExists()
    }

    @Test
    fun `the wave shows once the name is heard`() {
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                SetupWakeWordStep(
                    externalMicrophoneName = "AirPods",
                    didHearYou = true,
                    retryHintShown = false,
                    showsListeningWave = true,
                    downloadReady = true,
                    downloadPercent = null,
                    micLevel = 0f,
                    onContinue = {},
                )
            }
        }

        composeTestRule.onNodeWithTag(SETUP_LISTENING_WAVE_TEST_TAG).assertExists()
        composeTestRule.onNodeWithText("I heard you.").assertExists()
    }

    @Test
    fun `after the name is heard with the models still downloading the progress and the go-on note show under it`() {
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                SetupWakeWordStep(
                    externalMicrophoneName = "AirPods",
                    didHearYou = true,
                    retryHintShown = false,
                    showsListeningWave = false,
                    downloadReady = false,
                    downloadPercent = 62,
                    micLevel = 0f,
                    onContinue = {},
                )
            }
        }

        composeTestRule.onNodeWithText("Getting voice ready · 62%").assertExists()
        composeTestRule.onNodeWithText("You can go on; voice finishes getting ready in the background.").assertExists()
        composeTestRule.onNodeWithText("Continue").assertExists()
    }

    @Test
    fun `the download line is gone once the models are ready`() {
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                SetupWakeWordStep(
                    externalMicrophoneName = "AirPods",
                    didHearYou = true,
                    retryHintShown = false,
                    showsListeningWave = false,
                    downloadReady = true,
                    downloadPercent = null,
                    micLevel = 0f,
                    onContinue = {},
                )
            }
        }

        composeTestRule.onNodeWithText("Getting voice ready · 0%").assertDoesNotExist()
        composeTestRule.onNodeWithText("You can go on; voice finishes getting ready in the background.").assertDoesNotExist()
        composeTestRule.onNodeWithText("Continue").assertExists()
    }

    @Test
    fun `after the name is heard the body says the microphone and wake word work`() {
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                SetupWakeWordStep(
                    externalMicrophoneName = "AirPods",
                    didHearYou = true,
                    retryHintShown = false,
                    showsListeningWave = false,
                    downloadReady = true,
                    downloadPercent = null,
                    micLevel = 0f,
                    onContinue = {},
                )
            }
        }

        composeTestRule.onNodeWithText("Your microphone and wake word work.").assertExists()
        composeTestRule.onNodeWithText("Just the name. Watch for the wave when Auris hears you.").assertDoesNotExist()
    }

    @Test
    fun `before the name is heard the panel prompts with the wake word`() {
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                SetupWakeWordStep(
                    externalMicrophoneName = "AirPods",
                    didHearYou = false,
                    retryHintShown = false,
                    showsListeningWave = false,
                    downloadReady = true,
                    downloadPercent = null,
                    micLevel = 0f,
                    onContinue = {},
                )
            }
        }

        composeTestRule.onNodeWithText("\u201CAuris\u201D").assertExists()
    }
}
