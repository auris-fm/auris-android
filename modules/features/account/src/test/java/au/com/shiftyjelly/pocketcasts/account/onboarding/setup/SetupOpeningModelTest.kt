package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import android.content.SharedPreferences
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * The opening's decision logic before it starts: plays once, honours reduce motion, and ships its
 * bundled clip.
 */
@RunWith(RobolectricTestRunner::class)
class SetupOpeningModelTest {

    private val prefs: SharedPreferences = setupTestPrefs("setup_opening_model_test")

    private fun settings(): Settings = setupTestSettings(prefs)

    @Test
    fun `a fresh install plays the opening and starts at step one`() {
        val model = SetupOpeningModel(settings(), reduceMotion = false)

        assertTrue(model.shouldPlayVideo)
        assertTrue(model.shouldShowOpening)
        assertEquals(SetupStep.Headset, model.flow.step)
    }

    @Test
    fun `with reduce motion on the still lockup shows instead of the video`() {
        val model = SetupOpeningModel(settings(), reduceMotion = true)

        assertTrue(model.shouldShowOpening)
        assertFalse(model.shouldPlayVideo)
    }

    @Test
    fun `once the opening played it is not shown again`() {
        SetupFlowModel(settings()).markOpeningPlayed()
        val model = SetupOpeningModel(settings(), reduceMotion = false)

        assertFalse(model.shouldShowOpening)
        assertFalse(model.shouldPlayVideo)
    }

    @Test
    fun `the opening bundles its video asset`() {
        val resources = RuntimeEnvironment.getApplication().resources
        val id = resources.getIdentifier("onboarding_opening", "raw", RuntimeEnvironment.getApplication().packageName)

        assertNotEquals("onboarding_opening.mp4 must ship in the app as a raw resource", 0, id)
    }
}
