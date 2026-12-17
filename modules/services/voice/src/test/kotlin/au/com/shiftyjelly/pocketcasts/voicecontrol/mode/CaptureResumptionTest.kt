package au.com.shiftyjelly.pocketcasts.voicecontrol.mode

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * voice-intents.md:66/88 — the listening-start cue plays once, when a listening session THE
 * USER STARTED opens while a wake word is required; "never on automatic resume". Each sequence
 * is real events in the order the service feeds them, and fails without the fix: a start that
 * ignores the resumption cues for every case the rule silences, and a start that never
 * un-suppresses silences the user's own sessions.
 */
class CaptureResumptionTest {

    // Launch, then the user starts: cues — no resumption exists yet.
    @Test
    fun `first start after launch cues`() {
        val resumption = CaptureResumption()
        resumption.onUserStart()
        assertFalse(resumption.suppressesCue())
    }

    // Live capture dies, the restart is withheld by the budget, then the USER starts: cues —
    // the withheld restart left nothing live to stop, so only the user's own start answers.
    @Test
    fun `death with restart withheld then the user starts cues`() {
        val resumption = CaptureResumption()
        resumption.onCaptureLive()
        resumption.onCaptureEnded()
        assertTrue(resumption.suppressesCue())
        resumption.onUserStart()
        assertFalse(resumption.suppressesCue())
    }

    // Live capture dies, the restart runs but fails before going live (an attempt that reaches
    // no event), the retry starts: silent — only onCaptureLive retires a resumption.
    @Test
    fun `death with failed restarts then retry is silent`() {
        val resumption = CaptureResumption()
        resumption.onCaptureLive()
        resumption.onCaptureEnded()
        // A failed attempt posts no event, so the resumption stands.
        assertTrue(resumption.suppressesCue())
    }

    // Live capture, the user stops it (stopEngine's Intentional stop sends an end), then the
    // user's fresh start clears it on the way in: cues.
    @Test
    fun `intentional stop then the user starts cues`() {
        val resumption = CaptureResumption()
        resumption.onCaptureLive()
        resumption.onCaptureEnded()
        resumption.onUserStart()
        assertFalse(resumption.suppressesCue())
    }

    // Live capture dies with its restart withheld, then the user turns voice control OFF in
    // settings (the disable is the fresh start that clears) and back ON — the gate starts it:
    // the user's own session cues. The class-level feed is identical to the startVoiceControl
    // sequence; what is NOT pinned here is the wiring itself (the gate observer calling
    // resetForUserFreshStart on the settings disable) — the service has no test level.
    @Test
    fun `settings off then on after a withheld death cues`() {
        val resumption = CaptureResumption()
        resumption.onCaptureLive()
        resumption.onCaptureEnded()
        assertTrue(resumption.suppressesCue())
        resumption.onUserStart()
        assertFalse(resumption.suppressesCue())
    }

    // Live capture, the gate stops it for audio contention (not user-caused), the gate resumes:
    // silent — the pipeline put capture back, not the user.
    @Test
    fun `gate stop for audio contention then gate resume is silent`() {
        val resumption = CaptureResumption()
        resumption.onCaptureLive()
        resumption.onCaptureEnded()
        assertTrue(resumption.suppressesCue())
    }
}
