package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import au.com.shiftyjelly.pocketcasts.preferences.Settings

/** What the system microphone permission is, as step 2 sees it. */
enum class MicrophonePermission {
    NotDetermined,
    Granted,
    Denied,
}

/**
 * Step 2 — microphone access. The system sheet appears only when the person taps "Allow", never
 * on the screen's appearance and never twice for one install. Granted goes on to the wake word;
 * denied turns voice off and lands on the account step.
 */
class SetupMicrophoneModel(permission: MicrophonePermission) {

    var permission: MicrophonePermission = permission
        private set

    /** The prompt was asked for once; a second tap does not ask again. */
    var didRequest: Boolean = false
        private set

    /** The answer was denied: voice is off from here on. */
    var voiceTurnedOff: Boolean = false
        private set

    /**
     * True when this tap should show the system prompt: only while the permission is still
     * undetermined, and only once.
     */
    fun tappedAllow(): Boolean {
        if (didRequest || permission != MicrophonePermission.NotDetermined) return false
        didRequest = true
        return true
    }

    /**
     * The system answer came back. Granted advances to the wake word; denied turns voice off and
     * goes to the account step, where Settings → Voice Control asks again when voice is turned on.
     */
    fun resolve(granted: Boolean, flow: SetupFlowModel, settings: Settings) {
        permission = if (granted) MicrophonePermission.Granted else MicrophonePermission.Denied
        if (granted) {
            flow.advance()
        } else {
            voiceTurnedOff = true
            turnVoiceOff(flow, settings)
        }
    }
}
