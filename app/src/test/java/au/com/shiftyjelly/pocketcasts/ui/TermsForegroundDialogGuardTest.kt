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
    fun `the stale follow-up dialog blocks stacking too`() {
        // Agree with a stale outcome shows the stale variant while the gate is still
        // outdated; it must hold the guard until its own dismissal.
        val guard = TermsForegroundDialogGuard()
        guard.onShown()
        guard.onDismissed() // Agree's own dialog closes before the outcome lands
        guard.onShown() // the stale variant
        assertFalse(guard.canShow())
        guard.onDismissed()
        assertTrue(guard.canShow())
    }
}
