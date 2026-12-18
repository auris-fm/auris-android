package au.com.shiftyjelly.pocketcasts.settings.voice

import au.com.shiftyjelly.pocketcasts.settings.voice.MicRequestDecision.AppSettingsPage
import au.com.shiftyjelly.pocketcasts.settings.voice.MicRequestDecision.NothingToRecord
import au.com.shiftyjelly.pocketcasts.settings.voice.MicRequestDecision.None
import au.com.shiftyjelly.pocketcasts.settings.voice.MicRequestDecision.RecordDecline
import au.com.shiftyjelly.pocketcasts.settings.voice.MicRequestDecision.SystemDialog
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The Settings enable-toggle's microphone request policy (onboarding, part B).
 * The persisted `declinedOnce` record is read BEFORE the launch: rationale is
 * also false before the first-ever ask, so the record — not the rationale —
 * is what separates "still asking" from "the system will never ask again".
 * The record is set only by a decline whose result flipped the rationale to
 * true; a Back dismissal (denied, rationale still false) records nothing.
 * `declinedOnce` is a stored value, so every call below also stands for the
 * same call on a freshly rebuilt screen.
 */
class MicRequestDecisionTest {

    // ---- onToggle: the launch decision ----

    @Test
    fun `toggle off never asks - whatever the permission state`() {
        assertEquals(None, MicRequestDecision.onToggle(checked = false, granted = false, rationale = false, declinedOnce = false))
        assertEquals(None, MicRequestDecision.onToggle(checked = false, granted = false, rationale = false, declinedOnce = true))
        assertEquals(None, MicRequestDecision.onToggle(checked = false, granted = true, rationale = false, declinedOnce = true))
    }

    @Test
    fun `toggle on with the mic granted does nothing`() {
        assertEquals(None, MicRequestDecision.onToggle(checked = true, granted = true, rationale = false, declinedOnce = false))
        assertEquals(None, MicRequestDecision.onToggle(checked = true, granted = true, rationale = true, declinedOnce = true))
    }

    @Test
    fun `toggle on, never asked - first enable launches the system dialog`() {
        assertEquals(SystemDialog, MicRequestDecision.onToggle(checked = true, granted = false, rationale = false, declinedOnce = false))
        assertEquals(SystemDialog, MicRequestDecision.onToggle(checked = true, granted = false, rationale = true, declinedOnce = false))
    }

    @Test
    fun `toggle on after one recorded decline but rationale true - re-asks`() {
        // The system still shows the dialog (the decline was not yet permanent).
        assertEquals(SystemDialog, MicRequestDecision.onToggle(checked = true, granted = false, rationale = true, declinedOnce = true))
    }

    @Test
    fun `toggle on, permanently denied - record set and rationale false opens the app's settings page`() {
        assertEquals(AppSettingsPage, MicRequestDecision.onToggle(checked = true, granted = false, rationale = false, declinedOnce = true))
    }

    // ---- onPermissionResult: what the result records ----

    @Test
    fun `first deny - rationale flips true, record the decline`() {
        assertEquals(RecordDecline, MicRequestDecision.onPermissionResult(granted = false, rationaleNow = true))
    }

    @Test
    fun `second deny - system went permanent (rationale false), nothing to record`() {
        // The record from the first deny is what routes the NEXT enable to the
        // app's settings page; the second deny's result records nothing.
        assertEquals(NothingToRecord, MicRequestDecision.onPermissionResult(granted = false, rationaleNow = false))
    }

    @Test
    fun `back on the first dialog - denied but rationale still false, nothing recorded`() {
        // NOTE: identical inputs to the "second deny" test on purpose — the two
        // scenarios differ only in the EARLIER recorded decline (declinedOnce),
        // which the next onToggle reads, not in this result.
        assertEquals(NothingToRecord, MicRequestDecision.onPermissionResult(granted = false, rationaleNow = false))
    }

    @Test
    fun `grant - clear the decline record`() {
        // Declines twice, grants in system settings, later revoked there: the
        // system would show the dialog again, so a stale record would route the
        // next enable to the settings page instead. A grant clears the record.
        assertEquals(MicRequestDecision.ClearDecline, MicRequestDecision.onPermissionResult(granted = true, rationaleNow = false))
        assertEquals(MicRequestDecision.ClearDecline, MicRequestDecision.onPermissionResult(granted = true, rationaleNow = true))
    }
}
