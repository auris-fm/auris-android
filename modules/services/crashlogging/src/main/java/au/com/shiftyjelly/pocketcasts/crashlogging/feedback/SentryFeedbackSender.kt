package au.com.shiftyjelly.pocketcasts.crashlogging.feedback

import au.com.shiftyjelly.pocketcasts.crashlogging.BuildConfig
import au.com.shiftyjelly.pocketcasts.crashlogging.LocaleProvider
import au.com.shiftyjelly.pocketcasts.utils.log.FeedbackLogAttachment
import io.sentry.Attachment
import io.sentry.Hint
import io.sentry.Sentry
import io.sentry.protocol.Feedback
import io.sentry.protocol.SentryId
import io.sentry.protocol.User
import java.io.File
import java.time.Instant
import javax.inject.Inject

/**
 * Sends one Sentry User Feedback report through `Sentry.feedback().capture(feedback, hint,
 * scopeCallback)` (feedback-and-error-triage.md, What the apps send):
 *
 * - the message is the report's only field, and the redacted log rides in the hint as a single
 *   text attachment named `android-<version>-<build>-<UTC minute>.log`;
 * - the two tags are set on the scope copy of this call only, so later crash and error events
 *   never carry them; the copy's breadcrumbs are cleared for the same reason, since they carry
 *   screen names and request URLs;
 * - an empty [SentryId] means the SDK did not take the report (not running, or refused).
 *
 * Feedback is an explicit user action, so it is sent even when automatic crash reporting is off:
 * the crash reporting library's `beforeSend` gate only affects error events.
 */
internal class SentryFeedbackSender @Inject constructor(
    private val logDirectory: File,
    private val localeProvider: LocaleProvider,
) : FeedbackSender {

    override fun send(message: String, source: String): FeedbackSendResult {
        val attachment = Attachment(
            FeedbackLogAttachment.read(logDirectory),
            FeedbackLogAttachment.fileName(PLATFORM, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, Instant.now()),
            LOG_CONTENT_TYPE,
        )
        val hint = Hint().apply { addAttachment(attachment) }
        val sentryId = Sentry.feedback().capture(Feedback(message), hint) { scope ->
            scope.setTag(TAG_SOURCE, source)
            localeProvider.provideLocale()?.let { locale ->
                scope.setTag(TAG_APP_LANGUAGE, locale.toLanguageTag())
            }
            scope.clearBreadcrumbs()
            if (scope.user == null) {
                // Signed out the report carries no Sentry user. An empty id is what keeps
                // the Android SDK from filling its per-install id into a user-less event
                // (DefaultAndroidEventProcessor.mergeUser); an absent user would get it.
                scope.setUser(User().apply { id = "" })
            }
        }
        return if (sentryId == SentryId.EMPTY_ID) FeedbackSendResult.REFUSED else FeedbackSendResult.ACCEPTED
    }

    companion object {
        const val PLATFORM = "android"
        const val TAG_SOURCE = "source"
        const val SOURCE_HELP_FEEDBACK = FeedbackSender.SOURCE_HELP_FEEDBACK
        const val SOURCE_VOICE_FEEDBACK = FeedbackSender.SOURCE_VOICE_FEEDBACK
        const val TAG_APP_LANGUAGE = "app_language"
        private const val LOG_CONTENT_TYPE = "text/plain"
    }
}
