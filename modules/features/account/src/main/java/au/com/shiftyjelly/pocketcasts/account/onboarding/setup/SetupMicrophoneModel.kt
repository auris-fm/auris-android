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
 * on the screen's appearance and never twice for one install. With the microphone already
 * allowed (from Settings or an earlier run) the tap goes on without a prompt. Granted goes on to
 * the wake word; denied turns voice off and lands on the account step.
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

    /** The microphone is already allowed: there is nothing to ask. */
    val isGranted: Boolean get() = permission == MicrophonePermission.Granted

    /**
     * The "Allow microphone access" tap. True when this tap should show the system prompt: only
     * while the permission is still undetermined, and only once. With the microphone already
     * granted the tap continues without a prompt (returns false, advances).
     */
    fun tappedAllow(flow: SetupFlowModel, settings: Settings): Boolean {
        if (isGranted) {
            resolve(granted = true, flow, settings)
            return false
        }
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
