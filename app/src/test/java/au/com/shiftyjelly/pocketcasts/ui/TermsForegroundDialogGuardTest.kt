package au.com.shiftyjelly.pocketcasts.ui

import au.com.shiftyjelly.pocketcasts.ui.TermsForegroundDialogGuard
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
    fun `dismissing by either button lets the notice show again`() {
        listOf("agree", "not now").forEach { how ->
            val guard = TermsForegroundDialogGuard()
            guard.onShown()
            guard.onDismissed()
            assertTrue("after $how, the notice may show again", guard.canShow())
        }
    }

    @Test
    fun `the stale follow-up dialog is not blocked`() {
        // Agree can open the stale variant after the first dialog has gone; the guard
        // must already be clear by then.
        val guard = TermsForegroundDialogGuard()
        guard.onShown()
        guard.onDismissed() // Agree's own dialog closes before the outcome lands
        assertTrue(guard.canShow())
        guard.onShown() // the stale variant
        assertFalse(guard.canShow())
    }
}
