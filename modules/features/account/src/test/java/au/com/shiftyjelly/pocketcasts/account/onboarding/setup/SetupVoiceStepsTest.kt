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
 * Steps 1–3's decisions: the headset check and "Listen without voice", the microphone prompt
 * (only on tap; denied turns voice off), and the wake word (a hit moves on, a miss keeps
 * listening with a hint).
 */
@RunWith(RobolectricTestRunner::class)
class SetupVoiceStepsTest {

    private val prefs: SharedPreferences = setupTestPrefs("setup_voice_steps_test")

    private fun settings(): Settings = setupTestSettings(prefs)

    private fun flowAt(step: SetupStep): SetupFlowModel = SetupFlowModel(settings()).apply { jumpTo(step) }

    @Test
    fun `with an external microphone step 1 can continue and has no listen-without-voice hint`() {
        val headset = SetupHeadsetModel(hasExternalMicrophone = true)

        assertTrue(headset.canContinue)
        assertFalse(headset.showsListenWithoutVoiceHint)
    }

    @Test
    fun `without an external microphone step 1 cannot continue and says what setup still needs`() {
        val headset = SetupHeadsetModel(hasExternalMicrophone = false)

        assertFalse(headset.canContinue)
        assertTrue(headset.showsListenWithoutVoiceHint)
    }

    @Test
    fun `listen without voice turns voice off and lands on the account step`() {
        val settings = settings()
        val flow = flowAt(SetupStep.Headset)

        SetupHeadsetModel(hasExternalMicrophone = false).listenWithoutVoice(flow, settings)

        assertTrue(settings.voiceControlUserDisabled.value)
        assertEquals(SetupStep.Account, flow.step)
        assertEquals(SetupStep.Account, SetupFlowModel(settings).step)
    }

    @Test
    fun `the microphone prompt is asked only on tap and only once`() {
        val settings = settings()
        val flow = flowAt(SetupStep.Microphone)
        val microphone = SetupMicrophoneModel(MicrophonePermission.NotDetermined)

        assertTrue(microphone.tappedAllow(flow, settings))
        assertFalse(microphone.tappedAllow(flow, settings))
        assertEquals(SetupStep.Microphone, flow.step)
    }

    @Test
    fun `a granted microphone was already asked about and does not ask again`() {
        val settings = settings()
        val flow = flowAt(SetupStep.Microphone)
        val microphone = SetupMicrophoneModel(MicrophonePermission.Granted)

        assertFalse(microphone.tappedAllow(flow, settings))
    }

    @Test
    fun `a granted microphone continues on the tap without a prompt`() {
        val settings = settings()
        val flow = flowAt(SetupStep.Microphone)
        val microphone = SetupMicrophoneModel(MicrophonePermission.Granted)

        assertFalse(microphone.tappedAllow(flow, settings))

        assertEquals(SetupStep.WakeWord, flow.step)
    }

    @Test
    fun `step 2 with no external microphone connected is on step 1`() {
        val flow = flowAt(SetupStep.Microphone)

        flow.ensureExternalMicrophone(hasExternalMicrophone = false)

        assertEquals(SetupStep.Headset, flow.step)
        assertEquals(SetupStep.Headset, SetupFlowModel(settings()).step)
    }

    @Test
    fun `step 2 with an external microphone connected stays on step 2`() {
        val flow = flowAt(SetupStep.Microphone)

        flow.ensureExternalMicrophone(hasExternalMicrophone = true)

        assertEquals(SetupStep.Microphone, flow.step)
    }

    @Test
    fun `a missing external microphone does not move the later steps`() {
        for (step in listOf(SetupStep.Headset, SetupStep.WakeWord, SetupStep.Account)) {
            val flow = flowAt(step)

            flow.ensureExternalMicrophone(hasExternalMicrophone = false)

            assertEquals(step, flow.step)
        }
    }

    @Test
    fun `a granted microphone goes on to the wake word`() {
        val settings = settings()
        val flow = flowAt(SetupStep.Microphone)

        SetupMicrophoneModel(MicrophonePermission.NotDetermined).resolve(granted = true, flow = flow, settings = settings)

        assertEquals(SetupStep.WakeWord, flow.step)
        assertFalse(settings.voiceControlUserDisabled.value)
    }

    @Test
    fun `a denied microphone turns voice off and lands on the account step`() {
        val settings = settings()
        val flow = flowAt(SetupStep.Microphone)
        val microphone = SetupMicrophoneModel(MicrophonePermission.NotDetermined)

        microphone.resolve(granted = false, flow = flow, settings = settings)

        assertTrue(microphone.voiceTurnedOff)
        assertTrue(settings.voiceControlUserDisabled.value)
        assertEquals(SetupStep.Account, flow.step)
    }

    @Test
    fun `hearing the wake word confirms it and stays on step 3 for its Continue`() {
        val flow = flowAt(SetupStep.WakeWord)
        val wakeWord = SetupWakeWordModel()

        wakeWord.heardWakeWord(flow)

        assertTrue(wakeWord.didHearYou)
        assertEquals(SetupStep.WakeWord, flow.step)
    }

    @Test
    fun `the wave appears only once the name is heard`() {
        val flow = flowAt(SetupStep.WakeWord)
        val wakeWord = SetupWakeWordModel()

        // No wave while step 3 merely listens (spec ruling); a miss hint does not raise it either.
        assertFalse(wakeWord.showsListeningWave)

        wakeWord.showRetryHint()
        assertFalse(wakeWord.showsListeningWave)

        wakeWord.heardWakeWord(flow)
        assertFalse(wakeWord.isListening)
        assertTrue(wakeWord.showsListeningWave)
    }

    @Test
    fun `a missed wake word shows the hint and keeps listening`() {
        val wakeWord = SetupWakeWordModel()

        wakeWord.showRetryHint()

        assertTrue(wakeWord.retryHintShown)
        assertTrue(wakeWord.isListening)
        assertFalse(wakeWord.didHearYou)
    }

    @Test
    fun `a miss is eight seconds of active listening with no detection`() {
        val wakeWord = SetupWakeWordModel()

        // 7.75 s of active listening: not a miss yet.
        repeat(31) { wakeWord.tick(SetupWakeWordModel.TICK_SECONDS) }
        assertFalse(wakeWord.retryHintShown)

        wakeWord.tick(SetupWakeWordModel.TICK_SECONDS)
        assertTrue(wakeWord.retryHintShown)
        assertTrue("the hint is guidance, not an ending: setup keeps listening", wakeWord.isListening)
        assertFalse(wakeWord.didHearYou)
    }

    @Test
    fun `the hint stays shown and a later miss does not reset it`() {
        val wakeWord = SetupWakeWordModel()
        wakeWord.tick(SetupWakeWordModel.MISS_AFTER_SECONDS)
        assertTrue(wakeWord.retryHintShown)

        repeat(40) { wakeWord.tick(SetupWakeWordModel.TICK_SECONDS) }

        assertTrue(wakeWord.retryHintShown)
        assertTrue(wakeWord.isListening)
    }

    @Test
    fun `once the name is heard the miss clock shows no hint`() {
        val flow = flowAt(SetupStep.WakeWord)
        val wakeWord = SetupWakeWordModel()

        wakeWord.heardWakeWord(flow)
        repeat(40) { wakeWord.tick(SetupWakeWordModel.TICK_SECONDS) }

        assertFalse(wakeWord.retryHintShown)
    }
}
