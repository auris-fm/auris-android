package au.com.shiftyjelly.pocketcasts.crashlogging.feedback

/** What became of one feedback report handed to the crash reporting SDK. */
enum class FeedbackSendResult {
    /** The SDK took the report: it queues and retries it until it is delivered. */
    ACCEPTED,

    /** The SDK refused the report: it is not running, or it returned an empty event ID. */
    REFUSED,
}

/**
 * Sends the feedback form's message as one Sentry User Feedback report with the app's
 * redacted log attached (feedback-and-error-triage.md, What the apps send).
 */
interface FeedbackSender {
    fun send(message: String): FeedbackSendResult
}
