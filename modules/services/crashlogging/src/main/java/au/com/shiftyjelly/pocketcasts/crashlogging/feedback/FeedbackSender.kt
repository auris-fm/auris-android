package au.com.shiftyjelly.pocketcasts.crashlogging.feedback

/** What became of one feedback report handed to the crash reporting SDK. */
enum class FeedbackSendResult {
    /** The SDK took the report: it queues and retries it until it is delivered. */
    ACCEPTED,

    /** The SDK refused the report: it is not running, or it returned an empty event ID. */
    REFUSED,
}

/**
 * Sends a feedback message as one Sentry User Feedback report with the app's redacted log
 * attached (feedback-and-error-triage.md, What the apps send).
 *
 * [source] is the report's `source` tag: `help_feedback` from the Settings form, `voice_feedback`
 * from a confirmed voice request. The report is otherwise the same.
 */
interface FeedbackSender {
    fun send(message: String, source: String = SOURCE_HELP_FEEDBACK): FeedbackSendResult

    companion object {
        const val SOURCE_HELP_FEEDBACK = "help_feedback"
        const val SOURCE_VOICE_FEEDBACK = "voice_feedback"
    }
}
