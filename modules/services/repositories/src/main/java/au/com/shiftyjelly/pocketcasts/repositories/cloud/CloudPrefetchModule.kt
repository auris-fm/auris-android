package au.com.shiftyjelly.pocketcasts.repositories.cloud

import au.com.shiftyjelly.pocketcasts.repositories.fingerprint.CloudConfig
import au.com.shiftyjelly.pocketcasts.repositories.sync.SyncAccountManager
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Bindings for the playback-start prefetch path. The hinter is provided (not
 * bound) because its base URL is resolved per call — the cloud base URL can be
 * repointed between environments at runtime.
 */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class CloudPrefetchModule {

    @Binds
    abstract fun bindAurisScopedTokenProviding(
        impl: AurisAccountSessionTokenProvider,
    ): AurisScopedTokenProviding

    @Binds
    abstract fun bindPrefetchFlag(impl: CloudPrefetchSettings): CloudPrefetchFlag

    companion object {
        /**
         * The account session, as cloud code depends on it.
         *
         * ONE instance, because renewal rotates the refresh token: two providers each rotating
         * would revoke the other's chain (`refresh_reused`).
         */
        @Provides
        @Singleton
        fun provideAccountTokenProviding(
            syncAccountManager: SyncAccountManager,
            syncServiceManager: au.com.shiftyjelly.pocketcasts.servers.sync.SyncServiceManager,
        ): AurisAccountTokenProviding =
            SyncAccountTokenProviding(syncAccountManager, syncServiceManager)

        /**
         * The bearer every cloud call presents: the account session's own token.
         *
         * No exchange and no static `user_<uuid>` fallback — the Auris routes verify the account
         * session, and anything else they cannot verify. Callers that must never present an
         * invented identity (voice sharing) inject this type directly.
         */
        @Provides
        @Singleton
        fun provideAurisAccountSessionTokenProvider(
            tokens: AurisAccountTokenProviding,
        ): AurisAccountSessionTokenProvider = AurisAccountSessionTokenProvider(tokens)

        /**
         * The credential every cloud call presents.
         *
         * Config-gated *per call*: with no configured cutover the static
         * identity token is used exactly as before, and the moment an Auris
         * environment is configured the Auris-issued token takes over — no
         * restart, and no legacy bearer reaching the edge.
         */
        @Provides
        @Singleton
        fun provideCloudTokenProviding(
            cloudConfig: CloudConfig,
            staticIdentity: CloudStaticIdentityTokenProvider,
            accountSession: AurisAccountSessionTokenProvider,
        ): CloudTokenProviding = RoutingCloudTokenProviding(
            isAurisActive = { cloudConfig.baseUrl().isNotBlank() },
            auris = accountSession,
            legacy = staticIdentity,
        )

        @Provides
        @Singleton
        fun providePrefetchHinter(
            cloudConfig: CloudConfig,
            tokenProvider: CloudTokenProviding,
        ): CloudPrefetchHinter = CloudPrefetchClient(
            baseUrlProvider = { cloudConfig.baseUrl() },
            tokenProvider = tokenProvider,
        )
    }
}
