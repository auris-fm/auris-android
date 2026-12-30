package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
 * The opening has no buttons: the clip reaching its end must not be the only way off it, it ends
 * only once, and leaving drops it so coming back starts clean.
 */
@RunWith(RobolectricTestRunner::class)
class SetupOpeningTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun `the opening ends only once whichever comes first`() {
        var ends = 0
        val end = SetupOpeningEnd { ends++ }

        end.clipEnded()
        end.deadlinePassed()
        end.failed()

        assertEquals(1, ends)
    }

    @Test
    fun `with reduce motion the still lockup shows and ends after the clip's beat`() {
        composeTestRule.mainClock.autoAdvance = false
        var ends = 0
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                SetupOpening(shouldPlayVideo = false, onEnd = { ends++ })
            }
        }

        composeTestRule.onNodeWithText("Listen while life happens").assertExists()

        composeTestRule.mainClock.advanceTimeBy(SetupOpeningTiming.DURATION_MS - 100)
        assertEquals(0, ends)

        composeTestRule.mainClock.advanceTimeBy(200)
        assertEquals(1, ends)

        composeTestRule.mainClock.advanceTimeBy(10_000)
        assertEquals(1, ends)
    }

    @Test
    fun `leaving stops the opening from ending and coming back starts clean and still ends`() {
        composeTestRule.mainClock.autoAdvance = false
        var ends = 0
        var showing by mutableStateOf(true)
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                if (showing) {
                    SetupOpening(shouldPlayVideo = false, onEnd = { ends++ })
                }
            }
        }

        composeTestRule.mainClock.advanceTimeBy(1_000)
        showing = false
        // A frame applies the state change and takes the opening out of composition.
        composeTestRule.mainClock.advanceTimeByFrame()
        composeTestRule.waitForIdle()
        composeTestRule.mainClock.advanceTimeBy(10_000)
        assertEquals("nothing ends an opening that left", 0, ends)

        showing = true
        composeTestRule.mainClock.advanceTimeByFrame()
        composeTestRule.waitForIdle()
        composeTestRule.mainClock.advanceTimeBy(SetupOpeningTiming.DURATION_MS - 100)
        assertEquals(0, ends)
        composeTestRule.mainClock.advanceTimeBy(200)
        assertEquals(1, ends)
    }

    @Test
    fun `a clip that never ends still advances after its own length plus the grace`() {
        composeTestRule.mainClock.autoAdvance = false
        var ends = 0
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                SetupOpening(shouldPlayVideo = true, onEnd = { ends++ })
            }
        }

        composeTestRule.mainClock.advanceTimeBy(SetupOpeningTiming.DURATION_MS - 100)
        assertEquals(0, ends)

        composeTestRule.mainClock.advanceTimeBy(SetupOpeningTiming.STALL_GRACE_MS + 200)
        assertEquals(1, ends)

        composeTestRule.mainClock.advanceTimeBy(10_000)
        assertEquals(1, ends)
    }

    @Test
    fun `leaving with the clip playing does not end it and coming back plays again`() {
        composeTestRule.mainClock.autoAdvance = false
        var ends = 0
        var showing by mutableStateOf(true)
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                if (showing) {
                    SetupOpening(shouldPlayVideo = true, onEnd = { ends++ })
                }
            }
        }

        composeTestRule.mainClock.advanceTimeBy(1_000)
        showing = false
        composeTestRule.mainClock.advanceTimeByFrame()
        composeTestRule.waitForIdle()
        composeTestRule.mainClock.advanceTimeBy(10_000)
        assertEquals("nothing ends an opening that left", 0, ends)

        showing = true
        composeTestRule.mainClock.advanceTimeByFrame()
        composeTestRule.waitForIdle()
        composeTestRule.mainClock.advanceTimeBy(SetupOpeningTiming.FALLBACK_MS - 100)
        assertEquals(0, ends)
        composeTestRule.mainClock.advanceTimeBy(200)
        assertEquals(1, ends)
    }
}
