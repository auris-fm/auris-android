package au.com.shiftyjelly.pocketcasts.voicecontrol.engine

/**
 * The monotonic instant an in-progress utterance's sample was CAPTURED, on the same clock the
 * played reference's positions use. Its own type so the dependency graph can tell it apart from
 * the other clock-like providers.
 */
fun interface UtteranceCaptureInstantMs {
    fun instantMs(utteranceSample: Long): Long?
}
