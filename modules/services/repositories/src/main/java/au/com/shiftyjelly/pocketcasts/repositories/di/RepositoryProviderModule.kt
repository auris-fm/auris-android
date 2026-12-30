package au.com.shiftyjelly.pocketcasts.repositories.di

import android.accounts.AccountManager
import android.content.Context
import android.media.AudioManager
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import au.com.shiftyjelly.pocketcasts.payment.PaymentClient
import au.com.shiftyjelly.pocketcasts.payment.PaymentDataSource
import au.com.shiftyjelly.pocketcasts.payment.mock.MockBillingSettings
import au.com.shiftyjelly.pocketcasts.preferences.gateway.GatewayUrlProvider
import au.com.shiftyjelly.pocketcasts.repositories.BuildConfig
import au.com.shiftyjelly.pocketcasts.repositories.lists.ListRepository
import au.com.shiftyjelly.pocketcasts.repositories.payment.AnalyticsPaymentListener
import au.com.shiftyjelly.pocketcasts.repositories.payment.LoggingPaymentListener
import au.com.shiftyjelly.pocketcasts.repositories.playback.AudioManagerPlaybackConfigRegistrar
import au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackConfigRegistrar
import au.com.shiftyjelly.pocketcasts.repositories.playback.RoutedOutputQuery
import au.com.shiftyjelly.pocketcasts.repositories.playback.mediaRoutedOutputQuery
import au.com.shiftyjelly.pocketcasts.repositories.sync.SyncAccountManager
import au.com.shiftyjelly.pocketcasts.repositories.sync.SyncManager
import au.com.shiftyjelly.pocketcasts.servers.server.ListWebService
import au.com.shiftyjelly.pocketcasts.servers.sync.TokenHandler
import au.com.shiftyjelly.pocketcasts.utils.AppPlatform
import au.com.shiftyjelly.pocketcasts.utils.Util
import com.automattic.eventhorizon.EventHorizon
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
class RepositoryProviderModule {

    @Provides
    @Singleton
    fun providePlaybackConfigRegistrar(@ApplicationContext context: Context): PlaybackConfigRegistrar = AudioManagerPlaybackConfigRegistrar(
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager,
    )

    @Provides
    @Singleton
    fun provideRoutedOutputQuery(@ApplicationContext context: Context): RoutedOutputQuery = mediaRoutedOutputQuery(context)

    @Provides
    @Singleton
    fun provideTokenHandler(syncAccountManager: SyncAccountManager): TokenHandler = syncAccountManager

    @Provides
    @Singleton
    fun provideAppPlatform(@ApplicationContext context: Context): AppPlatform = Util.getAppPlatform(context)

    @Provides
    @Singleton
    @ProcessLifecycle
    fun processLifecycle(): LifecycleOwner = ProcessLifecycleOwner.get()

    @Provides
    @IntoSet
    fun provideLoggingListener(): PaymentClient.Listener {
        return LoggingPaymentListener()
    }

    @Provides
    @IntoSet
    fun provideAnalyticsListener(eventHorizon: EventHorizon): PaymentClient.Listener {
        return AnalyticsPaymentListener(eventHorizon)
    }

    @Provides
    @Singleton
    fun providePaymentDataSource(
        @ApplicationContext context: Context,
        listeners: Set<@JvmSuppressWildcards PaymentClient.Listener>,
    ): PaymentDataSource {
        // Exact match, no suffix stripping: the pre-existing intent is
        // billing on the release applicationId only — variant builds
        // (.debug, .tv, unit tests) deliberately take the fake path.
        // Upstream 8.26 moved release builds to the `switchable` source
        // (settings-driven mock via MockBillingSettings, which only knows the
        // `au.com.shiftyjelly.pocketcasts` package, so on `fm.auris` the mock
        // would be forced ON and nobody could buy or renew) -- release stays
        // on the REAL billing source, as on main.
        return if (context.packageName == BuildConfig.RELEASE_APPLICATION_ID) {
            PaymentDataSource.billing(context, listeners)
        } else {
            PaymentDataSource.fake()
        }
    }

    @Provides
    @Singleton
    internal fun provideDiscoverRepository(
        listWebService: ListWebService,
        syncManager: SyncManager,
        gatewayUrlProvider: GatewayUrlProvider,
        @ApplicationContext context: Context,
    ): ListRepository {
        val platform = when {
            Util.isAutomotive(context) -> ListRepository.PLATFORM_AUTOMOTIVE
            Util.isTv(context) -> ListRepository.PLATFORM_TV
            else -> ListRepository.PLATFORM_ANDROID
        }
        return ListRepository(
            listWebService,
            syncManager,
            platform,
            gatewayUrlProvider,
        )
    }

    @Provides
    @Singleton
    fun provideAccountManager(@ApplicationContext context: Context): AccountManager {
        return AccountManager.get(context)
    }
}
