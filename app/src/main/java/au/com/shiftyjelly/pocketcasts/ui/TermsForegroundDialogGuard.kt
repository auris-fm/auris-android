package au.com.shiftyjelly.pocketcasts.ui

/**
 * Keeps the updated-terms foreground notice to one dialog at a time (docs/specs/accounts.md):
 * the STARTED collector re-sees the gate's current value on every return to the foreground,
 * and without this the notice was asked onto the screen again while a copy was still up.
 * Either button dismisses the dialog, so both clear the guard.
 */
internal class TermsForegroundDialogGuard {
    private var showing = false

    fun canShow(): Boolean = !showing

    fun onShown() {
        showing = true
    }

    fun onDismissed() {
        showing = false
    }
}
