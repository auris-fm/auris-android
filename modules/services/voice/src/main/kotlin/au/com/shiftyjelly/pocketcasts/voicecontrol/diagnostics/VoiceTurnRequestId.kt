package au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics

/**
 * The request_id of the voice turn in flight, read by the staging log sink so every line
 * logged during that turn carries it (docs/specs/debug-log-upload.md). Plain holder on
 * purpose: the setter lives in the engine, the reader in the debug-only uploader, and no
 * upload code exists in the release artifact.
 */
object VoiceTurnRequestId {
    @Volatile
    var current: String? = null
}
