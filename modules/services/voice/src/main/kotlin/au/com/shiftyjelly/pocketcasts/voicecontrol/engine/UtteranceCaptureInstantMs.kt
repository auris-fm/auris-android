package au.com.shiftyjelly.pocketcasts.voicecontrol.engine

import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CaptureHardware
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.captureTimeNsForPosition

/**
 * The monotonic instant an in-progress utterance's sample was CAPTURED, on the same clock the
 * played reference's positions use. The generation names the utterance the caller's snapshot
 * carries: an instant for a stale generation must stay absent, never approximate. Its own type
 * so the dependency graph can tell it apart from the other clock-like providers.
 */
fun interface UtteranceCaptureInstantMs {
    fun instantMs(utteranceGeneration: Long, utteranceSample: Long): Long?
}

/**
 * The production conversion: the ACTIVE utterance snapshot's accounted absolute stream frame for
 * sample zero (pre-roll included), matched to the caller's snapshot generation, converted against
 * the capture stream's own getTimestamp observation. Null when the origin, the generation match,
 * or the clock observation is absent -- an absent binding stays absent, never stream start.
 */
class CaptureClockUtteranceInstantMs(private val captureHardware: CaptureHardware) : UtteranceCaptureInstantMs {
    override fun instantMs(utteranceGeneration: Long, utteranceSample: Long): Long? {
        val origin = captureHardware.getInProgressOrigin(utteranceGeneration) ?: return null
        val clock = captureHardware.getCaptureClock() ?: return null
        return captureTimeNsForPosition(clock, origin[1] + utteranceSample)?.div(1_000_000L)
    }
}
