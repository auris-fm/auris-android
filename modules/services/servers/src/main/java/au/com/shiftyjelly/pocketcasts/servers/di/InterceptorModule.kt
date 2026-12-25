package au.com.shiftyjelly.pocketcasts.servers.di

import android.content.Context
import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.servers.BuildConfig
import au.com.shiftyjelly.pocketcasts.servers.CleanAndRetryInterceptor
import au.com.shiftyjelly.pocketcasts.servers.OkHttpInterceptor
import au.com.shiftyjelly.pocketcasts.servers.PlatformUserAgent
import au.com.shiftyjelly.pocketcasts.servers.interceptors.BasicAuthInterceptor
import au.com.shiftyjelly.pocketcasts.servers.interceptors.HttpStatusUrlLoggingInterceptor
import au.com.shiftyjelly.pocketcasts.servers.interceptors.InternationalizationInterceptor
import au.com.shiftyjelly.pocketcasts.servers.interceptors.UserFileAuthInterceptor
import au.com.shiftyjelly.pocketcasts.servers.sync.TokenHandler
import au.com.shiftyjelly.pocketcasts.servers.sync.getAccessTokenBlocking
import au.com.shiftyjelly.pocketcasts.servers.toClientInterceptor
import au.com.shiftyjelly.pocketcasts.servers.toNetworkInterceptor
import au.com.shiftyjelly.pocketcasts.utils.log.LogBuffer
import com.automattic.android.tracks.crashlogging.CrashLoggingOkHttpInterceptorProvider
import com.automattic.android.tracks.crashlogging.FormattedUrl
import com.automattic.android.tracks.crashlogging.RequestFormatter
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.net.HttpURLConnection
import kotlin.time.Duration.Companion.minutes
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.logging.HttpLoggingInterceptor

@InstallIn(SingletonComponent::class)
@Module
object InterceptorModule {
    const val PC_PUBLIC_USER_AGENT = "Pocket Casts"
    const val PC_INTERNAL_USER_AGENT = "$PC_PUBLIC_USER_AGENT/Android/${BuildConfig.VERSION_NAME}"

    private val fiveMinutes = 5.minutes.inWholeSeconds
    private val cacheControlHeader = "Cache-Control"

    private val crashLoggingInterceptor = CrashLoggingOkHttpInterceptorProvider
        .createInstance(object : RequestFormatter {
            override fun formatRequestUrl(request: Request): FormattedUrl {
                return request.url.host.takeIf { it.contains("pocketcasts") } ?: "filtered"
            }
        })

    private val publicUserAgentInterceptor = Interceptor { chain ->
        val request = chain.request().newBuilder()
        request.header("User-Agent", PC_PUBLIC_USER_AGENT)
        chain.proceed(request.build())
    }

    private val internalUserAgentInterceptor = Interceptor { chain ->
        val request = chain.request().newBuilder()
        request.header("User-Agent", PC_INTERNAL_USER_AGENT)
        chain.proceed(request.build())
    }

    private val cacheControlInterceptor = Interceptor { chain ->
        val request = chain.request()
        val originalResponse = chain.proceed(request)
        var responseBuilder = originalResponse.newBuilder()
        if (request.url.host == BuildConfig.SERVER_CACHE_HOST) {
            responseBuilder = responseBuilder.header(cacheControlHeader, "public, max-age=$fiveMinutes")
        }
        responseBuilder.build()
    }

    private val cacheControlTranscriptsInterceptor = Interceptor { chain ->
        val request = chain.request()
        val originalResponse = chain.proceed(request)
        originalResponse.newBuilder()
            .removeHeader("Pragma") // Remove a header that prevents using cached repsonses
            .let { builder ->
                if (request.cacheControl.noCache) {
                    builder.header(cacheControlHeader, "public, max-age=$fiveMinutes")
                } else {
                    builder
                }
            }
            .build()
    }

    private val cleanAndRetryHeaders = listOf(
        // Remove our custom User-Agent. Internal ref: p1730724100345749-slack-C07J5LNP4SF
        "User-Agent",
        // Remove our custom i18n headers.
        InternationalizationInterceptor.APP_LANGUAGE_HEADER,
        InternationalizationInterceptor.USER_REGION_HEADER,
        // Remove Sentry stuff from requests as well to make it more pure.
        "sentry-trace",
        "baggage",
    )

    private val downloadsCleanAndRetryInterceptor = mediaCleanAndRetryInterceptor(LogBuffer.TAG_DOWNLOAD)

    private val playerCleanAndRetryInterceptor = mediaCleanAndRetryInterceptor(LogBuffer.TAG_PLAYBACK)

    private val artworkCleanAndRetryInterceptor = CleanAndRetryInterceptor(
        headersToRemove = cleanAndRetryHeaders,
        retryUserAgent = PlatformUserAgent.value,
    ).toClientInterceptor()

    private fun mediaCleanAndRetryInterceptor(logTag: String) = CleanAndRetryInterceptor(
        headersToRemove = cleanAndRetryHeaders,
        retryUserAgent = PlatformUserAgent.value,
        onRetried = { request, failedCode, retryCode ->
            if (request.method != "HEAD") {
                val host = request.url.host
                LogBuffer.i(logTag, "Retried $host with clean headers: HTTP $failedCode -> $retryCode")
            }
        },
    ).toClientInterceptor() // Must be client interceptor. Otherwise calls cannot be retried.

    private val basicAuthInterceptor = BasicAuthInterceptor().toClientInterceptor()

    private val httpStatusUrlLoggingInterceptor = HttpStatusUrlLoggingInterceptor().toClientInterceptor()

    @Provides
    @TokenInterceptor
    fun provideTokenInterceptor(
        tokenHandler: TokenHandler,
    ): Interceptor = buildTokenInterceptor(
        tokenHandler,
        // The shipped origin list only: no test origin is baked into any build's config.
        BuildConfig.AURIS_TOKEN_ORIGINS.split(",").map(String::trim).filter(String::isNotEmpty),
    )

    /** Test seam: the same interceptor, against origins the test owns. */
    internal fun buildTokenInterceptor(
        tokenHandler: TokenHandler,
        aurisOrigins: List<String>,
    ): Interceptor {
        val unauthenticatedEndpoints = setOf("security") // Don't attach a token to these methods because they get the token

        fun buildRequestWithToken(original: Request, token: AccessToken?): Request {
            val builder = original.newBuilder()
            if (token != null) {
                builder.addHeader("Authorization", "Bearer ${token.value}")
            }
            return builder.build()
        }

        /**
         * The token's audience is fixed by the build. It must not follow runtime state: whatever
         * could set a gateway override would otherwise decide who receives the credential.
         */
        fun Request.isAurisApiRequest(): Boolean = aurisOrigins.any { origin -> url.toString().isAtOrigin(origin) }

        return Interceptor { chain ->
            val original = chain.request()
            if (!original.isAurisApiRequest()) {
                // The account session token belongs to the Auris API. Pocket Casts hosts serve no
                // Auris account, and one token slot feeds both audiences, so only the destination
                // can keep the two apart. A network interceptor would not do: it would run again on
                // a redirect to another origin.
                chain.proceed(original)
            } else if (unauthenticatedEndpoints.contains(original.url.encodedPathSegments.firstOrNull())) {
                chain.proceed(original)
            } else {
                val token = tokenHandler.getAccessTokenBlocking()
                return@Interceptor if (token != null) {
                    val response = chain.proceed(buildRequestWithToken(original, token))
                    if (response.code == HttpURLConnection.HTTP_UNAUTHORIZED) {
                        tokenHandler.invalidateAccessToken()
                        response.close()
                        val newToken = tokenHandler.getAccessTokenBlocking()
                        chain.proceed(buildRequestWithToken(original, newToken))
                    } else {
                        response
                    }
                } else {
                    chain.proceed(original)
                }
            }
        }
    }

    @Provides
    @UserFileInterceptor
    fun provideUserFileAuthInterceptor(
        tokenHandler: TokenHandler,
    ): Interceptor {
        return UserFileAuthInterceptor(
            apiUrl = Settings.SERVER_API_URL.toHttpUrl(),
            tokenHandler = tokenHandler,
        )
    }

    @Provides
    @I18nInterceptor
    fun provideI18nInterceptor(
        @ApplicationContext context: Context,
        settings: Settings,
    ): Interceptor {
        return InternationalizationInterceptor(
            allowedHosts = listOf(BuildConfig.WEB_BASE_HOST, BuildConfig.SERVER_SHORT_HOST),
            provideLocale = { context.resources.configuration.locales[0] },
            provideRegion = { settings.discoverCountryCode.value },
        )
    }

    @Provides
    @Cached
    fun provideCachedInterceptors(
        @I18nInterceptor i18nInterceptor: Interceptor,
    ): List<OkHttpInterceptor> {
        return buildList {
            add(httpStatusUrlLoggingInterceptor)
            add(cacheControlInterceptor.toClientInterceptor())
            add(internalUserAgentInterceptor.toClientInterceptor())
            add(i18nInterceptor.toClientInterceptor())
            add(crashLoggingInterceptor.toClientInterceptor())

            if (BuildConfig.DEBUG) {
                val loggingInterceptor = HttpLoggingInterceptor().apply {
                    level = HttpLoggingInterceptor.Level.BODY
                }
                add(loggingInterceptor.toClientInterceptor())
            }
        }
    }

    @Provides
    @NoCache
    fun provideNoCacheInterceptors(
        @I18nInterceptor i18nInterceptor: Interceptor,
    ): List<OkHttpInterceptor> {
        return buildList {
            add(httpStatusUrlLoggingInterceptor)
            add(internalUserAgentInterceptor.toClientInterceptor())
            add(i18nInterceptor.toClientInterceptor())
            add(crashLoggingInterceptor.toClientInterceptor())

            if (BuildConfig.DEBUG) {
                val loggingInterceptor = HttpLoggingInterceptor().apply {
                    level = HttpLoggingInterceptor.Level.BODY
                }
                add(loggingInterceptor.toClientInterceptor())
            }
        }
    }

    @Provides
    @NoCacheTokened
    fun provideNoCacheTokenedInterceptors(
        @TokenInterceptor interceptor: Interceptor,
        @I18nInterceptor i18nInterceptor: Interceptor,
    ): List<OkHttpInterceptor> {
        return buildList {
            add(httpStatusUrlLoggingInterceptor)
            add(internalUserAgentInterceptor.toClientInterceptor())
            add(i18nInterceptor.toClientInterceptor())
            add(interceptor.toClientInterceptor())
            add(crashLoggingInterceptor.toClientInterceptor())

            if (BuildConfig.DEBUG) {
                val loggingInterceptor = HttpLoggingInterceptor().apply {
                    level = HttpLoggingInterceptor.Level.BODY
                }
                add(loggingInterceptor.toClientInterceptor())
            }
        }
    }

    @Provides
    @Downloads
    fun provideDownloadsInterceptors(
        @I18nInterceptor i18nInterceptor: Interceptor,
        @UserFileInterceptor userFileAuthInterceptor: Interceptor,
    ): List<OkHttpInterceptor> {
        return buildList {
            add(publicUserAgentInterceptor.toClientInterceptor())
            add(i18nInterceptor.toClientInterceptor())
            add(crashLoggingInterceptor.toClientInterceptor())
            add(basicAuthInterceptor)
            add(downloadsCleanAndRetryInterceptor)
            add(userFileAuthInterceptor.toClientInterceptor())

            if (BuildConfig.DEBUG) {
                val loggingInterceptor = HttpLoggingInterceptor().apply {
                    level = HttpLoggingInterceptor.Level.HEADERS
                }
                add(loggingInterceptor.toClientInterceptor())
            }
        }
    }

    @Provides
    @Transcripts
    fun provideTranscriptsInterceptors(
        @I18nInterceptor i18nInterceptor: Interceptor,
    ): List<OkHttpInterceptor> {
        return buildList {
            add(publicUserAgentInterceptor.toClientInterceptor())
            add(i18nInterceptor.toClientInterceptor())
            add(cacheControlTranscriptsInterceptor.toClientInterceptor())
            add(crashLoggingInterceptor.toClientInterceptor())

            if (BuildConfig.DEBUG) {
                val loggingInterceptor = HttpLoggingInterceptor().apply {
                    level = HttpLoggingInterceptor.Level.BODY
                }
                add(loggingInterceptor.toClientInterceptor())
            }

            add(cacheControlTranscriptsInterceptor.toNetworkInterceptor())
        }
    }

    @Provides
    @Player
    fun providePlayerInterceptors(
        @I18nInterceptor i18nInterceptor: Interceptor,
        @UserFileInterceptor userFileAuthInterceptor: Interceptor,
    ): List<OkHttpInterceptor> {
        return buildList {
            add(publicUserAgentInterceptor.toClientInterceptor())
            add(i18nInterceptor.toClientInterceptor())
            add(crashLoggingInterceptor.toClientInterceptor())
            add(basicAuthInterceptor)
            add(playerCleanAndRetryInterceptor)
            add(userFileAuthInterceptor.toClientInterceptor())

            if (BuildConfig.DEBUG) {
                val loggingInterceptor = HttpLoggingInterceptor().apply {
                    level = HttpLoggingInterceptor.Level.HEADERS
                }
                add(loggingInterceptor.toClientInterceptor())
            }
        }
    }

    @Provides
    @Artwork
    fun provideArtworkInterceptors(
        @I18nInterceptor i18nInterceptor: Interceptor,
    ): List<OkHttpInterceptor> {
        return buildList {
            add(publicUserAgentInterceptor.toClientInterceptor())
            add(i18nInterceptor.toClientInterceptor())
            add(crashLoggingInterceptor.toClientInterceptor())
            add(artworkCleanAndRetryInterceptor)

            if (BuildConfig.DEBUG) {
                val loggingInterceptor = HttpLoggingInterceptor().apply {
                    level = HttpLoggingInterceptor.Level.HEADERS
                }
                add(loggingInterceptor.toClientInterceptor())
            }
        }
    }
}

/** True when this URL sits at [origin], not merely shares its prefix (`api.auris.fm.evil` is not it). */
private fun String.isAtOrigin(origin: String): Boolean = startsWith(origin) &&
    getOrNull(origin.length).let { it == null || it == '/' || it == '?' || it == '#' }
