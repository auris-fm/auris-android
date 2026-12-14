package au.com.shiftyjelly.pocketcasts.settings.voice

import au.com.shiftyjelly.pocketcasts.settings.voice.MicRequestDecision.AppSettingsPage
import au.com.shiftyjelly.pocketcasts.settings.voice.MicRequestDecision.None
import au.com.shiftyjelly.pocketcasts.settings.voice.MicRequestDecision.SystemDialog
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The Settings enable-toggle's microphone request policy (onboarding, part B).
 * The launch decision reads the rationale BEFORE launching and pairs it with
 * the "the app has asked once" record, because rationale is also false before
 * the first-ever ask, where the dialog must still show.
 */
class MicRequestDecisionTest {

    // ---- onToggle: the launch decision ----

    @Test
    fun `toggle off never asks - whatever the permission state`() {
        // Turning voice OFF is not a request trigger, even with no mic.
        assertEquals(None, MicRequestDecision.onToggle(checked = false, granted = false, rationale = false, askedBefore = false))
        assertEquals(None, MicRequestDecision.onToggle(checked = false, granted = false, rationale = false, askedBefore = true))
        assertEquals(None, MicRequestDecision.onToggle(checked = false, granted = true, rationale = false, askedBefore = true))
    }

    @Test
    fun `toggle on with the mic granted does nothing`() {
        assertEquals(None, MicRequestDecision.onToggle(checked = true, granted = true, rationale = false, askedBefore = false))
        assertEquals(None, MicRequestDecision.onToggle(checked = true, granted = true, rationale = true, askedBefore = true))
    }

    @Test
    fun `toggle on, never asked - first enable launches the system dialog`() {
        // Rationale is false here too (never asked): the dialog must still show.
        assertEquals(SystemDialog, MicRequestDecision.onToggle(checked = true, granted = false, rationale = false, askedBefore = false))
        assertEquals(SystemDialog, MicRequestDecision.onToggle(checked = true, granted = false, rationale = true, askedBefore = false))
    }

    @Test
    fun `toggle on after a plain deny - re-asks`() {
        // A denial that did NOT flip the rationale to false is a plain decline:
        // the next enable launches the dialog again.
        assertEquals(SystemDialog, MicRequestDecision.onToggle(checked = true, granted = false, rationale = true, askedBefore = true))
    }

    @Test
    fun `toggle on, permanently denied - opens the app's system settings page`() {
        // Rationale already false before the launch AND the app has asked once:
        // the system will never show the dialog again, so the settings page is
        // the only useful path — on THIS enable.
        assertEquals(AppSettingsPage, MicRequestDecision.onToggle(checked = true, granted = false, rationale = false, askedBefore = true))
    }

    // ---- onPermissionResult: the request's own result ----

    @Test
    fun `a decline at the result does nothing - including a Back dismissal`() {
        // Nothing happens AT the result: no settings page on the second
        // "Don't allow", none on a Back dismissal of the first dialog. The
        // next enable re-reads the rationale and routes through onToggle.
        assertEquals(None, MicRequestDecision.onPermissionResult(granted = false))
        assertEquals(None, MicRequestDecision.onPermissionResult(granted = true))
    }
}
