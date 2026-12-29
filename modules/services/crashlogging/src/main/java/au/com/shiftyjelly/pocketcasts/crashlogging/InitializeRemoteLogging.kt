package au.com.shiftyjelly.pocketcasts.crashlogging

import au.com.shiftyjelly.pocketcasts.crashlogging.feedback.SentryReportOptions
import com.automattic.android.tracks.crashlogging.CrashLogging
import com.automattic.encryptedlogging.EncryptedLogging
import io.sentry.Sentry
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class InitializeRemoteLogging @Inject constructor(
    private val crashLogging: CrashLogging,
    private val encryptedLogging: EncryptedLogging,
) {
    operator fun invoke() {
        crashLogging.initialize()
        SentryReportOptions.apply(Sentry.getCurrentScopes().options)
        encryptedLogging.resetUploadStates()
        encryptedLogging.uploadEncryptedLogs()
    }
}
