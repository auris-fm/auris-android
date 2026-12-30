package au.com.shiftyjelly.pocketcasts.voicecontrol.engine

/**
 * The live capture input device id the platform reports as routed, or null when no input is
 * observed. Re-read on every collection chunk so a change of the selected input while a segment
 * is spoken can be detected: the sharing record of a segment whose input changed mid-speech is
 * discarded.
 */
fun interface CaptureInputDeviceId {
    fun current(): Int?
}
