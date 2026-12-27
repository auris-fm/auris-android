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
 * The five-step setup flow model: step order, progress counting, resume persistence and the
 * terminal state that reaching the player marks done.
 */
@RunWith(RobolectricTestRunner::class)
class SetupFlowModelTest {

    private val prefs: SharedPreferences = setupTestPrefs("setup_flow_model_test")

    /** A fresh Settings view over the same persisted prefs — a restart, as far as the flow is concerned. */
    private fun settings(): Settings = setupTestSettings(prefs)

    @Test
    fun `a fresh install starts at the headset step`() {
        val model = SetupFlowModel(settings())

        assertEquals(SetupStep.Headset, model.step)
        assertEquals(1, model.stepNumber)
        assertEquals(4, model.stepCount)
    }

    @Test
    fun `every step reports its one-based number`() {
        assertEquals(listOf(1, 2, 3, 4), SetupStep.entries.map { it.number })
        assertEquals(listOf(SetupStep.Headset, SetupStep.Microphone, SetupStep.WakeWord, SetupStep.Account), SetupStep.entries)
    }

    @Test
    fun `advancing walks the steps in order`() {
        val model = SetupFlowModel(settings())
        model.advance()
        assertEquals(SetupStep.Microphone, model.step)
        model.advance()
        assertEquals(SetupStep.WakeWord, model.step)
        model.advance()
        assertEquals(SetupStep.Account, model.step)
    }

    @Test
    fun `advancing past the last step stops at the account step`() {
        val model = SetupFlowModel(settings())
        repeat(5) { model.advance() }

        assertEquals(SetupStep.Account, model.step)
    }

    @Test
    fun `jumping to the account step is how listen without voice skips the voice steps`() {
        val model = SetupFlowModel(settings())
        model.jumpTo(SetupStep.Account)

        assertEquals(SetupStep.Account, model.step)
    }

    @Test
    fun `the current step survives a restart`() {
        val model = SetupFlowModel(settings())
        model.advance()
        model.advance()

        assertEquals(SetupStep.WakeWord, SetupFlowModel(settings()).step)
    }

    @Test
    fun `a fresh install has not started and does not play the opening twice`() {
        val model = SetupFlowModel(settings())

        assertFalse(model.hasStarted)
        assertTrue(model.shouldPlayOpening)
    }

    @Test
    fun `recording that setup started keeps the current step as the resume point`() {
        val model = SetupFlowModel(settings())
        model.advance()
        model.recordStarted()

        val reloaded = SetupFlowModel(settings())
        assertTrue(reloaded.hasStarted)
        assertEquals(SetupStep.Microphone, reloaded.step)
    }

    @Test
    fun `reaching the player marks the flow done and wipes the resume point`() {
        val model = SetupFlowModel(settings())
        model.jumpTo(SetupStep.Account)
        model.markDone()

        assertTrue(model.isDone)
        val reloaded = SetupFlowModel(settings())
        assertEquals(SetupStep.Headset, reloaded.step)
        assertTrue(reloaded.isDone)
        assertFalse(reloaded.hasStarted)
    }

    @Test
    fun `the opening plays only once per install`() {
        val model = SetupFlowModel(settings())
        assertTrue(model.shouldPlayOpening)

        model.markOpeningPlayed()

        assertFalse(model.shouldPlayOpening)
        assertFalse(SetupFlowModel(settings()).shouldPlayOpening)
    }

    @Test
    fun `replaying onboarding opens setup at step 1 without signing out`() {
        // A finished install: onboarding done, resumed mid-flow, opening seen.
        val finished = SetupFlowModel(settings())
        finished.jumpTo(SetupStep.WakeWord)
        finished.recordStarted()
        finished.markDone()
        settings().setHasDoneInitialOnboarding()

        // The developer menu's replay: forget completion and the resume point.
        val replaySettings = settings()
        replaySettings.resetInitialOnboardingDone()
        replaySettings.onboardingSetupDone.set(false, updateModifiedAt = false)
        replaySettings.onboardingSetupStep.set("", updateModifiedAt = false)
        replaySettings.onboardingSetupOpeningPlayed.set(false, updateModifiedAt = false)

        // Setup opens from the top, with the account untouched (no sign-out call anywhere).
        assertFalse(settings().hasCompletedOnboarding())
        val replayed = SetupFlowModel(settings())
        assertEquals(SetupStep.Headset, replayed.step)
        assertFalse(replayed.isDone)
        assertFalse(replayed.hasStarted)
        assertTrue(replayed.shouldPlayOpening)
    }
}
