package au.com.shiftyjelly.pocketcasts.debuglog

/**
 * What one upload attempt's outcome means (docs/specs/debug-log-upload.md): only a
 * transient failure is retried, and only once; any `4xx`, including a rate-limit `429`
 * and a `401`, is dropped without a retry.
 */
enum class DebugLogSendDecision {
    /** The batch is accepted; nothing is retried. */
    ACCEPTED,

    /** Transient (no connection, timeout, 5xx): retry this same batch once. */
    RETRY,

    /** Permanent refusal: drop the batch. */
    DROP,
}

object DebugLogSendPolicy {

    fun decide(statusCode: Int?): DebugLogSendDecision = when {
        statusCode == null -> DebugLogSendDecision.RETRY
        statusCode in 200..299 -> DebugLogSendDecision.ACCEPTED
        statusCode in 400..499 -> DebugLogSendDecision.DROP
        else -> DebugLogSendDecision.RETRY
    }
}
