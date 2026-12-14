package au.com.shiftyjelly.pocketcasts.voicecontrol

import android.content.Context
import android.content.Intent
import au.com.shiftyjelly.pocketcasts.account.AccountActivity
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.VoiceSignInPrompt
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/**
 * Opens the account flow when a signed-out question asks for credentials (onboarding spec:
 * the question ends in the sign-in sheet, not a generic failure).
 *
 * Launched from the voice service with NEW_TASK, the same way the mic-permission prompt is
 * raised today. Signed out, the account flow's start destination lands on sign-in —
 * Google first, email second — so no special intent extra is needed.
 */
class VoiceSignInPromptImpl @Inject constructor(
    @ApplicationContext private val context: Context,
) : VoiceSignInPrompt {
    override fun promptSignIn() {
        context.startActivity(
            Intent(context, AccountActivity::class.java)
                // NEW_TASK: raised from the voice service. CLEAR_TOP | SINGLE_TOP: asking twice
                // while the sheet is open reuses the open flow instead of stacking a second
                // sign-in screen over it (onboarding spec, E-review fix 3).
                .apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                },
        )
    }
}
