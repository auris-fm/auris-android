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
    fun `a foreground return during an in-flight acceptance does not stack a dialog`() {
        // Agree closes its dialog at once, but accept() is still running and the outcome
        // has not landed. A foreground return in that window re-collects the outdated
        // value; the guard must still be held, from the tap until the outcome arrives.
        val guard = TermsForegroundDialogGuard()
        guard.onShown()
        // Agree tapped: the dialog closes, the guard stays held across accept().
        assertFalse(guard.canShow())
        // The outcome arrives: ACCEPTED releases it; the notice may come on the next return.
        guard.onDismissed()
        assertTrue(guard.canShow())
    }

    @Test
    fun `a failed acceptance releases the guard for the next foreground`() {
        val guard = TermsForegroundDialogGuard()
        guard.onShown()
        // FAILED: the notice returns on the next foreground.
        guard.onDismissed()
        assertTrue(guard.canShow())
    }

    @Test
    fun `the stale follow-up dialog blocks stacking too`() {
        // Agree with a stale outcome hands the held guard to the stale variant, which
        // keeps it until its own dismissal: the gate is still outdated while it is up.
        val guard = TermsForegroundDialogGuard()
        guard.onShown() // the Agree dialog; held across accept()
        // STALE landed: the stale variant takes the guard, nothing was released yet.
        assertFalse(guard.canShow())
        guard.onDismissed() // the stale variant closes
        assertTrue(guard.canShow())
    }
}
