package au.com.shiftyjelly.pocketcasts.ui.helper

import android.content.Context
import android.text.method.LinkMovementMethod
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.text.HtmlCompat
import au.com.shiftyjelly.pocketcasts.preferences.TermsOfService
import au.com.shiftyjelly.pocketcasts.localization.R as LR

/**
 * The updated-terms notice (docs/specs/accounts.md#accounts) in one place, for every screen that
 * shows it: the account screen and the app's foreground. The message links the dated terms
 * document, and the buttons are the two the spec names — "Agree to updated Terms" and "Not now".
 *
 * The caller owns what each answer does: Agree posts through the acceptance gate, Not now only
 * dismisses this visit (the hold is the gate's, and it stands until an acceptance lands). The
 * stale variant is the one where the app's own version is older than the server's: only an
 * update fixes it, so it has a single OK.
 */
object TermsUpdatedDialog {

    fun show(
        context: Context,
        stale: Boolean,
        onAgree: () -> Unit,
        onNotNow: () -> Unit,
    ): AlertDialog {
        val message =
            if (stale) {
                context.getString(LR.string.terms_updated_stale)
            } else {
                // The string carries the link markup; fromHtml turns it into spans the
                // LinkMovementMethod below makes tappable.
                HtmlCompat.fromHtml(
                    context.getString(LR.string.terms_updated_message, TermsOfService.TERMS_URL),
                    HtmlCompat.FROM_HTML_MODE_LEGACY,
                )
            }
        val dialog = AlertDialog.Builder(context)
            .setTitle(context.getString(LR.string.terms_updated_title))
            .setMessage(message)
            .apply {
                if (stale) {
                    setPositiveButton(android.R.string.ok, null)
                } else {
                    // The click handler runs before the dialog is dismissed, so the caller
                    // can tell an explicit answer from back or a tap outside: it holds its
                    // one-dialog guard across the acceptance Agree starts, and only an
                    // explicit answer releases it.
                    setPositiveButton(LR.string.terms_updated_agree) { dialog, _ ->
                        onAgree()
                        dialog.dismiss()
                    }
                    setNegativeButton(LR.string.terms_updated_not_now) { dialog, _ ->
                        onNotNow()
                        dialog.dismiss()
                    }
                }
            }
            .show()
        dialog.findViewById<TextView>(android.R.id.message)?.movementMethod =
            LinkMovementMethod.getInstance()
        return dialog
    }
}
