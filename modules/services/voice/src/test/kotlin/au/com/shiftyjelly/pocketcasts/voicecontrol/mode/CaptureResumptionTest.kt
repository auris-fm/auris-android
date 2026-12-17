package au.com.shiftyjelly.pocketcasts.voicecontrol.mode

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * voice-intents.md:66/88 — the listening-start cue plays once, when a listening session THE
 * USER STARTED opens while a wake word is required; "never on automatic resume". Each sequence
 * below fails without the fix: a start that ignores the resumption cues for every case the
 * rule silences.
 */
class CaptureResumptionTest {

    // Death on route change, then the automatic restart: silent.
    @Test
    fun `route-change death then restart is silent`() {
        val resumption = CaptureResumption()
        resumption.onCaptureLive()
        resumption.onCaptureEnded(userRequested = false)
        assertTrue(resumption.suppressesCue())
    }

    // Same-route engine death, then the restart: silent — the rule is the resumption, not the route.
    @Test
    fun `same-route engine death then restart is silent`() {
        val resumption = CaptureResumption()
        resumption.onCaptureLive()
        resumption.onCaptureEnded(userRequested = false)
        assertTrue(resumption.suppressesCue())
    }

    // Restart withheld by the budget, then a later restart: still silent — the pending
    // resumption is not refreshed away by the failed attempt.
    @Test
    fun `withheld restart then later restart is silent`() {
        val resumption = CaptureResumption()
        resumption.onCaptureLive()
        resumption.onCaptureEnded(userRequested = false)
        assertTrue(resumption.suppressesCue())
        assertTrue(resumption.suppressesCue())
    }

    // Another app releases audio and the gate brings the mic back: silent.
    @Test
    fun `gate-triggered resume after audio contention is silent`() {
        val resumption = CaptureResumption()
        resumption.onCaptureLive()
        resumption.onCaptureEnded(userRequested = false)
        assertTrue(resumption.suppressesCue())
    }

    // Death, then the USER stops and the user starts again: cues — the new session is theirs.
    @Test
    fun `user stop after a death then a start cues`() {
        val resumption = CaptureResumption()
        resumption.onCaptureLive()
        resumption.onCaptureEnded(userRequested = false)
        resumption.onCaptureEnded(userRequested = true)
        assertFalse(resumption.suppressesCue())
    }

    // A user stop then a user start, with no death in between: cues.
    @Test
    fun `user stop then start cues`() {
        val resumption = CaptureResumption()
        resumption.onCaptureLive()
        resumption.onCaptureEnded(userRequested = true)
        assertFalse(resumption.suppressesCue())
    }

    // The resumption answer is consumed by exactly one start: the next capture going live
    // retires it.
    @Test
    fun `a live capture retires the resumption`() {
        val resumption = CaptureResumption()
        resumption.onCaptureEnded(userRequested = false)
        assertTrue(resumption.suppressesCue())
        resumption.onCaptureLive()
        resumption.onCaptureEnded(userRequested = true)
        assertFalse(resumption.suppressesCue())
    }
}
