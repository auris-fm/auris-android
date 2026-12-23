package au.com.shiftyjelly.pocketcasts.preferences.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What first-run setup lets the microphone do (voice-control-core.md: `SetupAllowsListening`
 * and the step-3 `ModelsReady` exception; onboarding.md "Listening during setup"), read from the
 * setup flow the app stores.
 */
class SetupListeningTest {

    private fun listening(
        step: SetupStep?,
        done: Boolean = false,
        firstRunRequested: Boolean = false,
        isLoggedIn: Boolean = false,
    ): SetupListening = SetupListening.of(
        stepName = step?.name ?: "",
        done = done,
        firstRunRequested = firstRunRequested,
        isLoggedIn = isLoggedIn,
    )

    @Test
    fun `a signed-in user is finished whatever step was left stored`() {
        // Setup is never presented to a signed-in user (SetupLaunch.shouldOpen), so a step left
        // behind from before the sign-in must not keep the microphone shut.
        assertEquals(SetupListening.Finished, listening(SetupStep.Microphone, isLoggedIn = true))
        assertEquals(SetupListening.Finished, listening(step = null, firstRunRequested = true, isLoggedIn = true))
    }

    @Test
    fun `a finished setup leaves listening to the gates own conditions`() {
        assertEquals(SetupListening.Finished, listening(step = null, done = true))
        assertTrue(SetupListening.Finished.allowsListening)
    }

    @Test
    fun `an install that never ran setup is treated as finished`() {
        // An upgraded install has no setup keys: it must not be silenced by the onboarding rule.
        assertEquals(SetupListening.Finished, listening(step = null, firstRunRequested = false))
    }

    @Test
    fun `a begun setup at step one does not allow listening`() {
        assertEquals(SetupListening.NotAllowed, listening(SetupStep.Headset, firstRunRequested = true))
        assertFalse(SetupListening.NotAllowed.allowsListening)
    }

    @Test
    fun `the opening before the flow recorded a step does not allow listening`() {
        assertEquals(SetupListening.NotAllowed, listening(step = null, firstRunRequested = true))
    }

    @Test
    fun `steps two and five do not allow listening`() {
        assertEquals(SetupListening.NotAllowed, listening(SetupStep.Microphone))
        assertEquals(SetupListening.NotAllowed, listening(SetupStep.Account))
    }

    @Test
    fun `step three allows listening before the models and runs only the wake-word stage`() {
        val atWakeWord = listening(SetupStep.WakeWord)

        assertEquals(SetupListening.WakeWord, atWakeWord)
        assertTrue(atWakeWord.allowsListening)
        assertTrue(atWakeWord.allowsListeningBeforeModels)
        assertTrue(atWakeWord.runsWakeWordStageOnly)
    }

    @Test
    fun `step four allows listening but still needs the models`() {
        val atCommands = listening(SetupStep.Commands)

        assertEquals(SetupListening.Commands, atCommands)
        assertTrue(atCommands.allowsListening)
        assertFalse(atCommands.allowsListeningBeforeModels)
        assertFalse(atCommands.runsWakeWordStageOnly)
    }
}
