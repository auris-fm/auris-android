package au.com.shiftyjelly.pocketcasts.ui.helper

import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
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
 * notification once-cap release, the Agree/stale/failure arms, the dialog's whole lifetime, and
 * the unanswered-dismiss rule; a host only supplies its [LifecycleOwner], its scope, and what
 * "Not now" means for it via [onNotNow].
 *
 * The guard stays held across the whole Agree path: the dialog is gone the moment Agree is
 * tapped, but accept() is still in flight, and a foreground return during the call must not
 * show the notice again on top of that one. So the dismissal of an answered dialog clears
 * nothing; back or a tap outside (no answer) does.
 *
 * The guard is process-wide and its releases must not die with the host (a rotation recreates
 * the activity, the automotive screen can be closed mid-call): the presenter watches the host's
 * lifecycle and, on ON_DESTROY, dismisses whichever dialog is showing and releases the guard —
 * unless an accept() is still in flight, whose own completion releases it.
 */
class TermsNoticePresenter(
    private val context: Context,
    private val scope: CoroutineScope,
    private val lifecycleOwner: LifecycleOwner,
    private val termsAcceptanceGate: TermsAcceptanceGate,
    private val termsHoldNotification: TermsHoldNotification,
    private val termsDialogGuard: TermsDialogGuard,
) {
    private var openDialog: androidx.appcompat.app.AlertDialog? = null
    private var acceptInFlight = false
    private var watching = false
    private var ownsGuard = false
    private var lifecycleObserver: LifecycleEventObserver? = null

    /** Shows the notice through the guard; returns false (and shows nothing) if one shows. */
    fun show(onNotNow: () -> Unit = {}): Boolean {
        if (!termsDialogGuard.canShow()) return false
        var answered = false
        ownsGuard = true
        termsDialogGuard.onShown()
        termsHoldNotification.onNoticeOpened()
        observeLifecycle()
        fun onAnswer() {
            answered = true
        }
        val dialog = TermsUpdatedDialog.show(
            context = context,
            stale = false,
            onAgree = {
                onAnswer()
                acceptInFlight = true
                scope.launch {
                    try {
                        when (withContext(NonCancellable) { termsAcceptanceGate.accept() }) {
                            // Accepted: the gate is current now, so the notice may show again
                            // if it ever goes outdated anew.
                            TermsAcceptanceOutcome.ACCEPTED -> release()

                            TermsAcceptanceOutcome.STALE -> {
                                // Hand the guard to the stale variant, which keeps it until
                                // it is closed: the gate is still outdated, and an unguarded
                                // variant would itself be stacked onto by the next foreground
                                // return.
                                showStale()
                            }

                            // The service did not answer or the commit was dropped; the notice
                            // returns on the next foreground, so release it now.
                            TermsAcceptanceOutcome.FAILED -> release()
                        }
                    } catch (e: CancellationException) {
                        // The host went away during the call (the dialog was dismissed on
                        // ON_DESTROY): release the guard, then let the cancellation end the
                        // coroutine as it should.
                        release()
                        throw e
                    } finally {
                        acceptInFlight = false
                    }
                }
            },
            onNotNow = {
                onAnswer()
                onNotNow()
                release()
            },
        ).also { openDialog = it }
            .setOnDismissListener {
                // Only an unanswered dismissal reaches here: back, or a tap outside.
                if (!answered) release()
            }
        return true
    }

    /** The stale variant takes over the guard until it is closed. */
    private fun showStale() {
        TermsUpdatedDialog.show(
            context = context,
            stale = true,
            onAgree = {},
            onNotNow = {},
        ).also { openDialog = it }
            .setOnDismissListener { release() }
    }

    /**
     * The one release path: only the presenter that holds the guard may release it (a finished
     * presenter's later ON_DESTROY must not free a guard another presenter took over). Stops
     * watching the host's lifecycle.
     */
    private fun release() {
        if (!ownsGuard) return
        ownsGuard = false
        termsDialogGuard.onDismissed()
        lifecycleObserver?.let { lifecycleOwner.lifecycle.removeObserver(it) }
        lifecycleObserver = null
    }

    private fun observeLifecycle() {
        if (watching) return
        watching = true
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) onHostDestroyed()
        }
        lifecycleObserver = observer
        lifecycleOwner.lifecycle.addObserver(observer)
    }

    private fun onHostDestroyed() {
        // A plain AlertDialog leaks its window when the host goes away (rotation, theme
        // change, a closed automotive screen) without calling the dismiss listener; the
        // presenter owns the dialog's lifetime, so it dismisses it and releases the guard —
        // unless an accept() is still in flight, whose own completion owns the release.
        openDialog?.dismiss()
        openDialog = null
        // Only this presenter's own guard: one that already released must not free the guard
        // a later presenter took over (the account screen's presenter outliving its flow). And
        // an accept() in flight owns its own release.
        if (!acceptInFlight) release()
    }
}
