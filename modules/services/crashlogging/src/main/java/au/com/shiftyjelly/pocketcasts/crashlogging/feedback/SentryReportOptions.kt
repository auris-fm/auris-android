package au.com.shiftyjelly.pocketcasts.crashlogging.feedback

import io.sentry.SentryOptions

/**
 * Adjusts the options the crash logging library started the Sentry SDK with, once:
 *
 * - client reports (counts of discarded events) are off: nobody reads them;
 * - a feedback report drops the sending thread's stack traces and the device's per-install
 *   id, which the Android SDK adds to every event itself. Error events keep both
 *   (feedback-and-error-triage.md, What the apps send).
 */
internal object SentryReportOptions {
    fun apply(options: SentryOptions) {
        options.isSendClientReports = false
        options.beforeSendFeedback = SentryOptions.BeforeSendCallback { event, _ ->
            event.threads = null
            event.contexts.device?.id = null
            event
        }
    }
}
