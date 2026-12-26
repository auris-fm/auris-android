package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import android.content.SharedPreferences
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Whether a launch opens the setup flow: a first run does, a setup left unfinished resumes at
 * the step it stopped on, and an upgraded install that never started setup is left alone.
 */
@RunWith(RobolectricTestRunner::class)
class SetupLaunchTest {

    private val prefs: SharedPreferences = setupTestPrefs("setup_launch_test")

    private fun settings(): Settings = setupTestSettings(prefs)

    @Test
    fun `a first run opens setup`() {
        assertEquals(SetupLaunch.FirstRun, SetupLaunch.decision(settings(), firstRunRequested = true))
    }

    @Test
    fun `an upgraded install that never started setup is left alone`() {
        assertEquals(SetupLaunch.None, SetupLaunch.decision(settings(), firstRunRequested = false))
    }

    @Test
    fun `a setup left unfinished resumes at the step it stopped on`() {
        val flow = SetupFlowModel(settings())
        flow.advance()
        flow.recordStarted()

        assertEquals(SetupLaunch.Resume(SetupStep.Microphone), SetupLaunch.decision(settings(), firstRunRequested = false))
    }

    @Test
    fun `a finished setup is not opened again, even on a first run request`() {
        SetupFlowModel(settings()).markDone()

        assertEquals(SetupLaunch.None, SetupLaunch.decision(settings(), firstRunRequested = true))
        assertEquals(SetupLaunch.None, SetupLaunch.decision(settings(), firstRunRequested = false))
    }

    @Test
    fun `presenting the flow records that setup began`() {
        assertEquals(SetupLaunch.FirstRun, SetupLaunch.onPresent(settings(), firstRunRequested = true))
        assertEquals(SetupLaunch.Resume(SetupStep.Headset), SetupLaunch.decision(settings(), firstRunRequested = false))
    }

    @Test
    fun `presenting is not recorded for an upgraded install that never started setup`() {
        assertEquals(SetupLaunch.None, SetupLaunch.onPresent(settings(), firstRunRequested = false))
        assertEquals(SetupLaunch.None, SetupLaunch.decision(settings(), firstRunRequested = false))
        assertEquals(false, SetupFlowModel(settings()).hasStarted)
    }

    @Test
    fun `a launch opens setup on a first run, a resume, and never on an upgraded install`() {
        val prefs = setupTestPrefs("setup_launch_open_test")
        val fresh = setupTestSettings(prefs)
        assertTrue(SetupLaunch.shouldOpen(fresh, isLoggedIn = false, isPairingDeepLink = false))

        SetupFlowModel(fresh).apply {
            advance()
            recordStarted()
        }
        assertTrue(SetupLaunch.shouldOpen(setupTestSettings(prefs), isLoggedIn = false, isPairingDeepLink = false))

        // An upgraded install: onboarding is done, and setup was never begun.
        val upgradedPrefs = setupTestPrefs("setup_launch_upgraded_test")
        val upgraded = setupTestSettings(upgradedPrefs)
        upgraded.setHasDoneInitialOnboarding()
        assertFalse(SetupLaunch.shouldOpen(setupTestSettings(upgradedPrefs), isLoggedIn = false, isPairingDeepLink = false))
    }

    @Test
    fun `a signed-in launch or a pairing link does not open setup`() {
        val prefs = setupTestPrefs("setup_launch_signed_in_test")
        assertFalse(SetupLaunch.shouldOpen(setupTestSettings(prefs), isLoggedIn = true, isPairingDeepLink = false))
        assertFalse(SetupLaunch.shouldOpen(setupTestSettings(prefs), isLoggedIn = false, isPairingDeepLink = true))
    }
}
