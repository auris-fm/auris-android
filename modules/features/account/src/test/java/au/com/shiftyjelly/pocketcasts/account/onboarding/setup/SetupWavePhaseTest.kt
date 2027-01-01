package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The wave's phase steps only while it animates, and turning Reduce Motion on mid-step settles
 * the phase back to 0 instead of freezing it wherever the sweep had reached.
 */
@RunWith(RobolectricTestRunner::class)
class SetupWavePhaseTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun `turning reduce motion on mid-step settles the phase to zero`() {
        val reduceMotion = mutableStateOf(false)
        lateinit var phase: State<Float>
        composeTestRule.mainClock.autoAdvance = false

        composeTestRule.setContent {
            phase = setupWavePhase(reduceMotion.value)
        }
        composeTestRule.mainClock.advanceTimeBy(10 * SETUP_WAVE_FRAME_MS)
        composeTestRule.waitForIdle()
        assertTrue("the wave advanced while animating", phase.value > 0f)

        reduceMotion.value = true
        // A frame has to run for the recomposition to swap the effect key and relaunch it.
        composeTestRule.mainClock.autoAdvance = true
        composeTestRule.waitForIdle()
        assertEquals(0f, phase.value)
        composeTestRule.mainClock.advanceTimeBy(5 * SETUP_WAVE_FRAME_MS)
        composeTestRule.waitForIdle()
        assertEquals("phase stays settled while reduce motion is on", 0f, phase.value)
    }
}
