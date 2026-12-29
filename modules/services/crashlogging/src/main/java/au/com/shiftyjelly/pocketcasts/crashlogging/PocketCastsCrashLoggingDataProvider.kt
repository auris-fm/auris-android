package au.com.shiftyjelly.pocketcasts.crashlogging

import com.automattic.android.tracks.crashlogging.CrashLoggingDataProvider
import com.automattic.android.tracks.crashlogging.CrashLoggingUser
import com.automattic.android.tracks.crashlogging.ErrorSampling
import com.automattic.android.tracks.crashlogging.EventLevel
import com.automattic.android.tracks.crashlogging.ExtraKnownKey
import com.automattic.android.tracks.crashlogging.PerformanceMonitoringConfig
import com.automattic.android.tracks.crashlogging.ReleaseName
import java.io.File
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

internal class PocketCastsCrashLoggingDataProvider @Inject constructor(
    observeUser: ObserveUser,
    private val crashReportPermissionCheck: CrashReportPermissionCheck,
    private val buildDataProvider: BuildDataProvider,
    private val logQueueing: LogQueueing,
    private val applicationFilesDir: File,
    private val connectionStatusProvider: ConnectionStatusProvider,
    localeProvider: LocaleProvider,
) : CrashLoggingDataProvider {

    override val applicationContextProvider: Flow<Map<String, String>> = flowOf(
        listOfNotNull(
            GLOBAL_TAG_APP_PLATFORM to BuildConfig.BUILD_PLATFORM,
            buildDataProvider.installSource?.let { GLOBAL_TAG_INSTALL_SOURCE to it },
        ).toMap(),
    )

    // The crash logging library reports this as the Sentry environment. Triage only lists
    // production issues: Play release builds are production, staging (the debug build) is
    // staging, and the non-distributed build types stay development.
    override val buildType: String = sentryEnvironment(BuildConfig.BUILD_TYPE)

    override val enableCrashLoggingLogs: Boolean = false

    override val locale: Locale? = localeProvider.provideLocale()

    override val performanceMonitoringConfig = PerformanceMonitoringConfig.Enabled(
        sampleRate = 0.01,
        profilesSampleRate = 0.01,
    )

    override val releaseName = ReleaseName.SetByTracksLibrary

    override val sentryDSN: String = BuildConfig.SENTRY_DSN

    // The Sentry user is the Auris account ID only: no email, no name, and nothing when
    // signed out (feedback-and-error-triage.md).
    override val user: Flow<CrashLoggingUser?> = observeUser.invoke().map { user ->
        user?.let {
            CrashLoggingUser(userID = it.id)
        }
    }

    override fun crashLoggingEnabled(): Boolean {
        return crashReportPermissionCheck.invoke()
    }

    override fun extraKnownKeys(): List<ExtraKnownKey> {
        return listOf(EXTRA_UUID)
    }

    override fun provideExtrasForEvent(
        currentExtras: Map<ExtraKnownKey, String>,
        eventLevel: EventLevel,
    ): Map<ExtraKnownKey, String> {
        return currentExtras + if (currentExtras[EXTRA_UUID] == null) {
            appendEncryptedLogsUuid(eventLevel)
        } else {
            emptyMap()
        }
    }

    private fun appendEncryptedLogsUuid(eventLevel: EventLevel): Map<ExtraKnownKey, String> {
        val uuid = UUID.randomUUID().toString()
        // Attach the uuid only when a log was actually accepted. Asking the queue
        // rather than recognising a wrapper type means ANY refusing implementation
        // suppresses the extra, so triage is never pointed at a log that does not
        // exist.
        val queued = logQueueing.tryEnqueueLog(
            uuid,
            File(applicationFilesDir, "debug.log"),
            shouldUploadImmediately = eventLevel != EventLevel.FATAL &&
                connectionStatusProvider.isConnected(),
        )
        return if (queued) mapOf(EXTRA_UUID to uuid) else emptyMap()
    }

    override fun shouldDropWrappingException(module: String, type: String, value: String): Boolean {
        return false
    }

    override val errorSampling: ErrorSampling
        get() = if (buildDataProvider.buildPlatform == "mobile") {
            ErrorSampling.Enabled(MOBILE_ERROR_SAMPLING)
        } else {
            ErrorSampling.Disabled
        }

    companion object {
        const val GLOBAL_TAG_APP_PLATFORM = "app.platform"
        const val GLOBAL_TAG_INSTALL_SOURCE = "app.install_source"
        const val MOBILE_ERROR_SAMPLING = 0.3
        const val EXTRA_UUID = "uuid"
        const val ENVIRONMENT_PRODUCTION = "production"
        const val ENVIRONMENT_STAGING = "staging"
        const val ENVIRONMENT_DEVELOPMENT = "development"

        internal fun sentryEnvironment(buildType: String): String = when (buildType) {
            "release" -> ENVIRONMENT_PRODUCTION
            "debug" -> ENVIRONMENT_STAGING
            else -> ENVIRONMENT_DEVELOPMENT
        }
    }
}
