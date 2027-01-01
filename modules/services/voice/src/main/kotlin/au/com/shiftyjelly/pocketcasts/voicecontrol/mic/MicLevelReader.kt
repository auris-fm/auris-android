package au.com.shiftyjelly.pocketcasts.voicecontrol.mic

import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.OboeNative
import javax.inject.Inject

/** Reads the capture pipeline's live input level (int16-domain RMS). A seam for tests. */
fun interface MicLevelReader {
    /** The energy gate's input RMS for the most recent frame; a level only, never audio. */
    fun read(): Double
}

/** The real reader: the capture pipeline's JNI level getter. */
class OboeMicLevelReader @Inject constructor() : MicLevelReader {
    override fun read(): Double = OboeNative.nativeGetInputLevel() / 1000.0
}
