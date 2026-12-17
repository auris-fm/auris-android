package au.com.shiftyjelly.pocketcasts.debuglog

/**
 * What one upload attempt's outcome means (docs/specs/debug-log-upload.md): only a
 * transient failure is retried, and only once; a `401` refreshes the token and re-sends
 * the batch once as its one retry; any other `4xx` is dropped.
 */
enum class DebugLogSendDecision {
    /** The batch is accepted; nothing is retried. */
    ACCEPTED,

    /** Transient (no connection, timeout, 5xx): retry this same batch once. */
    RETRY,

    /** The token was refused: refresh, then re-send this batch as its one retry. */
    REFRESH_AND_RETRY,

    /** Permanent refusal: drop the batch. */
    DROP,
}

object DebugLogSendPolicy {

    fun decide(statusCode: Int?): DebugLogSendDecision = when {
        statusCode == null -> DebugLogSendDecision.RETRY
        statusCode in 200..299 -> DebugLogSendDecision.ACCEPTED
        statusCode == 401 -> DebugLogSendDecision.REFRESH_AND_RETRY
        statusCode in 400..499 -> DebugLogSendDecision.DROP
        else -> DebugLogSendDecision.RETRY
    }
}
