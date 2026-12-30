package au.com.shiftyjelly.pocketcasts.repositories.cloud

import au.com.shiftyjelly.pocketcasts.repositories.fingerprint.CloudConfig
import au.com.shiftyjelly.pocketcasts.repositories.sync.SyncAccountManager
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsAcceptanceGate
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsOutdatedReading
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsSessionFeeding
import au.com.shiftyjelly.pocketcasts.servers.sync.TermsOutdatedSignalling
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

    @Binds
    abstract fun bindTermsSessionFeeding(
        impl: TermsAcceptanceGate,
    ): TermsSessionFeeding

    @Binds
    abstract fun bindTermsOutdatedReading(
        impl: TermsAcceptanceGate,
    ): TermsOutdatedReading

    companion object {
        /**
         * The account session, as cloud code depends on it.
         *
         * Sharing matters and is not a convenience: the refresh chain is instance state, so two
         * instances would each rotate the refresh token and revoke the other's chain
         * (`refresh_reused`). Callers that must never fall back to the legacy static identity --
         * the Voice Sharing account/upload path (@spec `5d5b0d7a`) -- inject THIS type
         * rather than the routing interface, so no cutover flag can silently swap the bearer they
         * present for a `user_<uuid>` the Auris-only routes cannot verify.
         * ONE instance, because renewal rotates the refresh token: two providers each rotating
         * would revoke the other's chain (`refresh_reused`).
         */
        @Provides
        @Singleton
        fun provideAccountTokenProviding(
            syncAccountManager: SyncAccountManager,
            sessionRefresher: au.com.shiftyjelly.pocketcasts.repositories.sync.AurisSessionRefresher,
        ): AurisAccountTokenProviding = SyncAccountTokenProviding(syncAccountManager, sessionRefresher)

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
            termsAcceptanceGate: TermsAcceptanceGate,
        ): AurisAccountSessionTokenProvider = AurisAccountSessionTokenProvider(tokens, termsAcceptanceGate)

        /**
         * The credential every cloud call presents: the account session, with no legacy
         * branch. A blank cloud config means NO bearer — callers fail closed — never the
         * trust-on-first-use `user_<uuid>` the Auris routes cannot verify.
         */
        @Provides
        @Singleton
        fun provideCloudTokenProviding(
            accountSession: AurisAccountSessionTokenProvider,
        ): CloudTokenProviding = accountSession

        @Provides
        @Singleton
        fun providePrefetchHinter(
            cloudConfig: CloudConfig,
            tokenProvider: CloudTokenProviding,
            termsOutdatedSignalling: TermsOutdatedSignalling,
        ): CloudPrefetchHinter = CloudPrefetchClient(
            baseUrlProvider = { cloudConfig.baseUrl() },
            tokenProvider = tokenProvider,
            onTermsOutdated = termsOutdatedSignalling::onTermsOutdated,
        )
    }
}
