package au.com.shiftyjelly.pocketcasts.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TermsForegroundDialogGuardTest {

    @Test
    fun `a fresh guard lets the notice show`() {
        assertTrue(TermsForegroundDialogGuard().canShow())
    }

    @Test
    fun `a second foreground return does not stack a dialog while one is showing`() {
        // The bug this guards: repeatOnLifecycle re-collects the gate's current value on
        // every return to the foreground, so a dialog still on screen was asked to show
        // again on top of itself.
        val guard = TermsForegroundDialogGuard()
        guard.onShown()
        assertFalse(guard.canShow())
    }

    @Test
    fun `a cancel by back or a tap outside re-allows the notice`() {
        // The dialog can be cancelled without either button firing; the dismiss listener
        // is what clears the guard, and the notice must come back on the next foreground.
        val guard = TermsForegroundDialogGuard()
        guard.onShown()
        guard.onDismissed()
        assertTrue(guard.canShow())
    }

    @Test
    fun `the guard is held until an Agree outcome, then released`() {
        // The guard's own rule: the caller holds it across the acceptance. Agree closes its
        // dialog at once while accept() is still running, and the dialog's dismissal
        // releases nothing — the guard stays held across the call so a foreground return in
        // that window does not stack the notice on top of the one accepting. The outcome
        // releases it: ACCEPTED or FAILED, the notice may return on the next foreground.
        // The wiring that does this is MainActivity's; TermsForegroundDialogWiringTest runs it.
        val guard = TermsForegroundDialogGuard()
        guard.onShown()
        // Agree tapped, dialog closed, accept() in flight: still held.
        assertFalse(guard.canShow())
        // The outcome lands: released.
        guard.onDismissed()
        assertTrue(guard.canShow())
    }

    @Test
    fun `the stale follow-up dialog blocks stacking too`() {
        // The STALE sequence's rule: Agree hands the held guard to the stale variant, which
        // keeps it until its own dismissal: the gate is still outdated while it is up.
        // TermsForegroundDialogWiringTest runs that hand-off through MainActivity.
        val guard = TermsForegroundDialogGuard()
        guard.onShown() // the Agree dialog; held across accept()
        // STALE landed: the stale variant takes the guard, nothing was released yet.
        assertFalse(guard.canShow())
        guard.onDismissed() // the stale variant closes
        assertTrue(guard.canShow())
    }
}
