package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import android.content.SharedPreferences
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupPracticeCommand
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Step 4's model: each command is confirmed only by the player's real state, the skip only by a
 * landed 30-second jump, and until the models are on disk the step shows the download and
 * "Practice later".
 */
@RunWith(RobolectricTestRunner::class)
class SetupPracticeModelTest {

    private val prefs: SharedPreferences = setupTestPrefs("setup_practice_model_test")

    private fun settings(): Settings = setupTestSettings(prefs)

    private fun flowAt(step: SetupStep): SetupFlowModel = SetupFlowModel(settings()).apply { jumpTo(step) }

    @Test
    fun `practice starts on pause with the models ready`() {
        val model = SetupPracticeModel(downloadReady = true)

        assertEquals(SetupPracticeCommand.Pause, model.currentCommand)
        assertTrue(model.downloadReady)
    }

    @Test
    fun `each command advances only when the player confirms it`() {
        val model = SetupPracticeModel(downloadReady = true)

        model.record(SetupPracticeCommand.Pause)
        model.playerDidPause()
        assertEquals(SetupPracticeCommand.Play, model.currentCommand)

        model.record(SetupPracticeCommand.Play)
        model.playerDidPlay()
        assertEquals(SetupPracticeCommand.SkipAhead, model.currentCommand)

        model.record(SetupPracticeCommand.SkipAhead)
        model.playerDidSkip(bySeconds = 30)
        assertEquals(SetupPracticeCommand.Done, model.currentCommand)
    }

    @Test
    fun `a skip short of the asked amount does not confirm`() {
        val model = SetupPracticeModel(downloadReady = true)
        model.record(SetupPracticeCommand.Pause)
        model.playerDidPause()
        model.record(SetupPracticeCommand.Play)
        model.playerDidPlay()

        model.record(SetupPracticeCommand.SkipAhead)
        model.playerDidSkip(bySeconds = 9)

        assertEquals(SetupPracticeCommand.SkipAhead, model.currentCommand)
    }

    @Test
    fun `an unfinished download shows percent and offers practice later`() {
        val settings = settings()
        val flow = flowAt(SetupStep.Commands)
        val model = SetupPracticeModel(downloadReady = false)

        assertNull(model.currentCommand)
        model.updateDownload(62)
        assertEquals(62, model.downloadPercent)

        model.practiceLater(flow)

        assertEquals(SetupStep.Account, flow.step)
    }

    @Test
    fun `practice later is not possible once the models are ready`() {
        val flow = flowAt(SetupStep.Commands)
        val model = SetupPracticeModel(downloadReady = true)

        model.practiceLater(flow)

        assertEquals(SetupStep.Commands, flow.step)
    }

    @Test
    fun `a download that finishes on the step starts practice`() {
        val model = SetupPracticeModel(downloadReady = false)

        model.downloadBecameReady()

        assertTrue(model.downloadReady)
        assertNull(model.downloadPercent)
        assertEquals(SetupPracticeCommand.Pause, model.currentCommand)
    }

    @Test
    fun `a ready step is not rewound by a late readiness`() {
        val model = SetupPracticeModel(downloadReady = true)
        model.record(SetupPracticeCommand.Pause)
        model.playerDidPause()

        model.downloadBecameReady()

        assertEquals(SetupPracticeCommand.Play, model.currentCommand)
    }

    @Test
    fun `finishing practice goes to the account step and records that practice was done`() {
        val settings = settings()
        val flow = flowAt(SetupStep.Commands)
        val model = SetupPracticeModel(downloadReady = true)

        model.finish(flow, settings)

        assertEquals(SetupStep.Account, flow.step)
        assertTrue(settings.onboardingGuidedFirstTryPractised.value)
    }
}
