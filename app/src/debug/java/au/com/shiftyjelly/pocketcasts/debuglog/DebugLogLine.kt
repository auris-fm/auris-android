package au.com.shiftyjelly.pocketcasts.debuglog

/**
 * One queued log line, exactly the fields the wire format carries:
 * `{ts, level, tag, message, request_id?, cut?}` (docs/specs/debug-log-upload.md).
 * Redaction and cutting happen later, on the sender's own thread; this is raw.
 */
data class DebugLogLine(
    val ts: Long,
    val level: String,
    val tag: String,
    val message: String,
    val requestId: String?,
    val cut: Boolean = false,
)
