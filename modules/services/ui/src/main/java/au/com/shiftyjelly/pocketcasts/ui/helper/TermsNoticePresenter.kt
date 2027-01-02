package au.com.shiftyjelly.pocketcasts.ui.helper

import android.content.Context
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsAcceptanceGate
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsAcceptanceOutcome
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsDialogGuard
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsHoldNotification
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The updated-terms notice's ONE dialog flow (docs/specs/accounts.md#accounts), for every host
 * that can show it: MainActivity on the app's foreground, and the account screen on a host
 * without a MainActivity (automotive). It owns the process-wide [TermsDialogGuard], the
 * notification once-cap release, the Agree/stale/failure arms, and the unanswered-dismiss rule;
 * a host only supplies what "Not now" means for it via [onNotNow].
 *
 * The guard stays held across the whole Agree path: the dialog is gone the moment Agree is
 * tapped, but accept() is still in flight, and a foreground return during the call must not
 * show the notice again on top of that one. So the dismissal of an answered dialog clears
 * nothing; back or a tap outside (no answer) does.
 */
class TermsNoticePresenter(
    private val context: Context,
    private val scope: CoroutineScope,
    private val termsAcceptanceGate: TermsAcceptanceGate,
    private val termsHoldNotification: TermsHoldNotification,
    private val termsDialogGuard: TermsDialogGuard,
) {
    /** Shows the notice through the guard; returns false (and shows nothing) if one shows. */
    fun show(onNotNow: () -> Unit = {}): Boolean {
        if (!termsDialogGuard.canShow()) return false
        var answered = false
        termsDialogGuard.onShown()
        termsHoldNotification.onNoticeOpened()
        fun onAnswer() {
            answered = true
        }
        TermsUpdatedDialog.show(
            context = context,
            stale = false,
            onAgree = {
                onAnswer()
                scope.launch {
                    // The guard is process-wide: a host destroyed mid-call (the automotive
                    // screen closed during the network) must not leave it held forever. The
                    // acceptance itself runs NonCancellable (it is a commit that must land
                    // once posted), and the guard is released if the host goes away.
                    try {
                        when (withContext(NonCancellable) { termsAcceptanceGate.accept() }) {
                            // Accepted: the gate is current now, so the notice may show again
                            // if it ever goes outdated anew.
                            TermsAcceptanceOutcome.ACCEPTED -> termsDialogGuard.onDismissed()

                            TermsAcceptanceOutcome.STALE -> {
                                // Hand the guard to the stale variant, which keeps it until
                                // it is closed: the gate is still outdated, and an unguarded
                                // variant would itself be stacked onto by the next foreground
                                // return. A dead host shows nothing: release the guard instead.
                                if (!showStale()) termsDialogGuard.onDismissed()
                            }

                            // The service did not answer or the commit was dropped; the notice
                            // returns on the next foreground, so release it now.
                            TermsAcceptanceOutcome.FAILED -> termsDialogGuard.onDismissed()
                        }
                    } catch (e: CancellationException) {
                        // The host went away during the call: whatever the answer was, no
                        // dialog is left to own the guard, so release it.
                        termsDialogGuard.onDismissed()
                    }
                }
            },
            onNotNow = {
                onAnswer()
                onNotNow()
                termsDialogGuard.onDismissed()
            },
        ).setOnDismissListener {
            // Only an unanswered dismissal reaches here: back, or a tap outside.
            if (!answered) termsDialogGuard.onDismissed()
        }
        return true
    }

    /** The stale variant; false when the host can no longer show a dialog. */
    private fun showStale(): Boolean {
        return try {
            TermsUpdatedDialog.show(
                context = context,
                stale = true,
                onAgree = {},
                onNotNow = {},
            ).setOnDismissListener { termsDialogGuard.onDismissed() }
            true
        } catch (e: RuntimeException) {
            // A dead activity/context cannot host a dialog (WindowManager.BadTokenException,
            // IllegalStateException on a destroyed host).
            false
        }
    }
}
