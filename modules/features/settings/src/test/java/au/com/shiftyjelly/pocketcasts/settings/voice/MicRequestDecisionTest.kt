package au.com.shiftyjelly.pocketcasts.settings.voice

import au.com.shiftyjelly.pocketcasts.settings.voice.MicRequestDecision.AppSettingsPage
import au.com.shiftyjelly.pocketcasts.settings.voice.MicRequestDecision.SystemDialog
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The Settings enable-toggle's microphone request policy (onboarding, part B).
 * Decided from the request's OWN result, never from rationale alone:
 * rationale is also false before the app has ever asked, where the dialog
 * must still show (reviewer 83f9f388).
 */
class MicRequestDecisionTest {

    @Test
    fun `never asked - first enable launches the system dialog`() {
        // Permission not granted, no request has come back yet: the system
        // still shows its dialog, even though rationale is false.
        assertEquals(SystemDialog, MicRequestDecision.beforeFirstRequest(granted = false))
    }

    @Test
    fun `plain deny - re-asks on the next enable`() {
        // A denial that did NOT flip shouldShowRequestPermissionRationale to
        // false is a plain deny: nothing extra, the next enable re-asks.
        assertEquals(SystemDialog, MicRequestDecision.beforeFirstRequest(granted = false))
        assertEquals(
            SystemDialog,
            MicRequestDecision.afterRequest(granted = false, rationale = true),
        )
    }

    @Test
    fun `permanently denied - opens the app's system settings page`() {
        // The request itself came back denied AND the system will never show
        // the dialog again (rationale false): opening the dialog again would
        // do nothing, so the app's settings page is the only useful path.
        assertEquals(
            AppSettingsPage,
            MicRequestDecision.afterRequest(granted = false, rationale = false),
        )
    }
}
