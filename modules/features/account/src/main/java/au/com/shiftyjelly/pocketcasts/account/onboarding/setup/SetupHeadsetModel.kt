package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupStep

/**
 * Step 1 — the headset check. Setup asks for an external microphone; without one the truth is
 * stated plainly and "Listen without voice" is the only way forward.
 */
class SetupHeadsetModel(val hasExternalMicrophone: Boolean) {

    /** "Continue" only exists with an external microphone connected. */
    val canContinue: Boolean get() = hasExternalMicrophone

    /** What setup still needs: not an error, and it does not offer a skip. */
    val showsListenWithoutVoiceHint: Boolean get() = !hasExternalMicrophone

    /**
     * "Listen without voice": voice stays off until the person turns it on in Settings, and the
     * flow lands on the account step.
     */
    fun listenWithoutVoice(flow: SetupFlowModel, settings: Settings) {
        turnVoiceOff(flow, settings)
    }
}

/**
 * Turns voice off from setup ("Listen without voice" or a denied microphone) through the same
 * setting the Settings switch and the voice gate read, and lands on the account step.
 */
fun turnVoiceOff(flow: SetupFlowModel, settings: Settings) {
    settings.voiceControlUserDisabled.set(true, updateModifiedAt = false)
    flow.jumpTo(SetupStep.Account)
}
