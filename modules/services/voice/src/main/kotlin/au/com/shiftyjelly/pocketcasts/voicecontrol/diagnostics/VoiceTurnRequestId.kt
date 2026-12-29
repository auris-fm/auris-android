package au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics

/**
 * The request_id of the voice turn in flight, so every line logged during that turn carries
 * it. Plain holder on purpose: the setter lives in the engine and the reader is whichever
 * log sink is attached to Timber.
 */
object VoiceTurnRequestId {
    @Volatile
    var current: String? = null
}
