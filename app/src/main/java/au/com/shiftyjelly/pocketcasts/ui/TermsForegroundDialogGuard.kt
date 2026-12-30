package au.com.shiftyjelly.pocketcasts.ui

/**
 * Keeps the updated-terms foreground notice to one dialog at a time (docs/specs/accounts.md):
 * the STARTED collector re-sees the gate's current value on every return to the foreground,
 * and without this the notice was asked onto the screen again while a copy was still up.
 * Not now and a cancel (back or a tap outside) clear the guard. Agree holds it across the
 * acceptance it starts: ACCEPTED and FAILED clear it when the outcome lands, and STALE hands
 * it to the stale dialog, which keeps it until it is closed.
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
