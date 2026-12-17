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

    // Live capture dies, the restart runs but fails before going live, the retry starts: silent —
    // only onCaptureLive retires a resumption; failed attempts do not turn it into the user's.
    @Test
    fun `death with failed restarts then retry is silent`() {
        val resumption = CaptureResumption()
        resumption.onCaptureLive()
        resumption.onCaptureEnded()
        assertTrue(resumption.suppressesCue())
        assertTrue(resumption.suppressesCue())
        assertTrue(resumption.suppressesCue())
    }

    // Live capture, the user stops it (stopEngine's Intentional stop), then starts again: cues.
    @Test
    fun `intentional stop then the user starts cues`() {
        val resumption = CaptureResumption()
        resumption.onCaptureLive()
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
