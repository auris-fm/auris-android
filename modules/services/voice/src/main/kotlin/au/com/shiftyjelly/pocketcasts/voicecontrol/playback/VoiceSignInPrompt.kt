package au.com.shiftyjelly.pocketcasts.voicecontrol.playback

/**
 * Opens the platform's sign-in surface (onboarding spec: a signed-out question ends in the
 * sign-in sheet, not a generic failure).
 *
 * The voice module cannot see the account UI, so the app module binds the implementation
 * (it launches the account activity, which lands on sign-in when signed out). The sink calls
 * it only when a question failed for lack of a credential — never for other failures, and
 * never for local playback commands, which need no account.
 */
interface VoiceSignInPrompt {
    fun promptSignIn()

    /** No-op for callers (mostly tests) that never exercise the sign-in path. */
    companion object {
        val NONE: VoiceSignInPrompt = object : VoiceSignInPrompt {
            override fun promptSignIn() {}
        }
    }
}
