package au.com.shiftyjelly.pocketcasts.crashlogging.di

import android.app.Application
import android.content.Context
import au.com.shiftyjelly.pocketcasts.coroutines.di.ApplicationScope
import au.com.shiftyjelly.pocketcasts.crashlogging.BuildConfig
import au.com.shiftyjelly.pocketcasts.crashlogging.BuildDataProvider
import au.com.shiftyjelly.pocketcasts.crashlogging.ContextBasedLocaleProvider
import au.com.shiftyjelly.pocketcasts.crashlogging.FilteringCrashLogging
import au.com.shiftyjelly.pocketcasts.crashlogging.KeyGuardedEncryptedLogging
import au.com.shiftyjelly.pocketcasts.crashlogging.LocaleProvider
import au.com.shiftyjelly.pocketcasts.crashlogging.LogQueueing
import au.com.shiftyjelly.pocketcasts.crashlogging.PocketCastsCrashLoggingDataProvider
import au.com.shiftyjelly.pocketcasts.crashlogging.feedback.FeedbackSender
import au.com.shiftyjelly.pocketcasts.crashlogging.feedback.SentryFeedbackSender
import au.com.shiftyjelly.pocketcasts.utils.AppPlatform
import au.com.shiftyjelly.pocketcasts.utils.Util
import com.automattic.android.tracks.crashlogging.CrashLogging
import com.automattic.android.tracks.crashlogging.CrashLoggingProvider
import com.automattic.encryptedlogging.EncryptedLogging
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope

@Module
@InstallIn(SingletonComponent::class)
abstract class CrashLoggingModule {

    @Binds
    internal abstract fun bindLocaleProvider(localeProvider: ContextBasedLocaleProvider): LocaleProvider

    @Binds
    internal abstract fun bindFeedbackSender(feedbackSender: SentryFeedbackSender): FeedbackSender

    companion object {
        @Provides
        fun provideEncryptedLogging(@ApplicationContext context: Context): EncryptedLogging {
            // Guard the key BEFORE the SDK can use it: an unconfigured release
            // carries "", and the SDK's upload path throws on any key that is not
            // exactly 32 bytes, on a scope with no exception handler.
            return KeyGuardedEncryptedLogging(
                delegate = EncryptedLogging.getInstance(
                    context = context,
                    encryptedLoggingKey = BuildConfig.ENCRYPTION_KEY,
                    clientSecret = BuildConfig.APP_SECRET,
                ),
                encryptedLoggingKey = BuildConfig.ENCRYPTION_KEY,
            )
        }

        @Provides
        fun provideLogQueueing(encryptedLogging: EncryptedLogging): LogQueueing {
            // The guarded instance answers for itself; anything else always accepts.
            return encryptedLogging as? LogQueueing ?: object : LogQueueing {
                override fun tryEnqueueLog(uuid: String, file: File, shouldUploadImmediately: Boolean): Boolean {
                    encryptedLogging.enqueueSendingEncryptedLogs(uuid, file, shouldUploadImmediately)
                    return true
                }
            }
        }

        @Provides
        fun provideBuildDataProvider(@ApplicationContext context: Context): BuildDataProvider {
            return object : BuildDataProvider {
                override val buildPlatform: String = BuildConfig.BUILD_PLATFORM
                override val installSource: String? = if (Util.getAppPlatform(context) == AppPlatform.Tv) {
                    Util.getInstallSource(context).analyticsValue
                } else {
                    null
                }
            }
        }

        @Provides
        fun provideApplicationFilesDir(@ApplicationContext application: Context): File {
            return File(application.filesDir, "logs")
        }

        @Provides
        @Singleton
        internal fun provideCrashLogging(
            @ApplicationContext application: Context,
            @ApplicationScope scope: CoroutineScope,
            crashLoggingDataProvider: PocketCastsCrashLoggingDataProvider,
        ): CrashLogging {
            return FilteringCrashLogging(
                CrashLoggingProvider.createInstance(
                    application as Application,
                    crashLoggingDataProvider,
                    scope,
                ),
            )
        }
    }
}
