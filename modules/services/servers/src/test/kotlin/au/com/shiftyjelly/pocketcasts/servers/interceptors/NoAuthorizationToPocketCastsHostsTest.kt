package au.com.shiftyjelly.pocketcasts.servers.interceptors

import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.servers.BuildConfig
import au.com.shiftyjelly.pocketcasts.servers.OkHttpInterceptor
import au.com.shiftyjelly.pocketcasts.servers.addInterceptors
import au.com.shiftyjelly.pocketcasts.servers.di.InterceptorModule
import au.com.shiftyjelly.pocketcasts.servers.sync.TermsOutdatedSignalling
import au.com.shiftyjelly.pocketcasts.servers.sync.TokenHandler
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * No request to a Pocket Casts host may carry our account bearer.
 *
 * The leak this pins was `UserFileAuthInterceptor` on the `@Downloads` and `@Player` clients,
 * which sent the bearer to `https://api.pocketcasts.com/files`. The check therefore builds the
 * clients from the providers' real interceptor lists (`InterceptorModule`), with the real
 * `AurisTokenInterceptor` armed for an Auris origin, and drives a `https://api.pocketcasts.com`
 * request through each: an Authorization header added anywhere in the chain shows up on the
 * request the network layer sees.
 */
@RunWith(RobolectricTestRunner::class)
class NoAuthorizationToPocketCastsHostsTest {

    private val pocketCastsHosts = listOf(
        "api.pocketcasts.com",
        "refresh.pocketcasts.com",
        "cache.pocketcasts.com",
        "static.pocketcasts.com",
        "api.pocketcasts.net",
        "pca.st",
    )

    private val tokenHandler = FakeTokenHandler(AccessToken("auris-access-token"))

    @Test
    fun `no client the providers build sends our authorization to a Pocket Casts host`() {
        val i18n = InternationalizationInterceptor(
            allowedHosts = listOf(BuildConfig.WEB_BASE_HOST, BuildConfig.SERVER_SHORT_HOST),
            provideLocale = { java.util.Locale.US },
            provideRegion = { "US" },
        )
        val token = AurisTokenInterceptor(tokenHandler, listOf(AURIS_ORIGIN))
        val terms = TermsOutdatedSignalling { }

        val lists: Map<String, List<OkHttpInterceptor>> = mapOf(
            "cached" to InterceptorModule.provideCachedInterceptors(i18n),
            "noCache" to InterceptorModule.provideNoCacheInterceptors(i18n),
            "noCacheTokened" to InterceptorModule.provideNoCacheTokenedInterceptors(token, i18n, terms),
            "downloads" to InterceptorModule.provideDownloadsInterceptors(i18n),
            "player" to InterceptorModule.providePlayerInterceptors(i18n),
            "artwork" to InterceptorModule.provideArtworkInterceptors(i18n),
            "transcripts" to InterceptorModule.provideTranscriptsInterceptors(i18n),
        )

        // The MockWebServer stands in for the network itself: the client is pointed at it as an
        // HTTP proxy, so the request it records is exactly what left the chain, after every
        // application AND network interceptor. A plain-http URL avoids DNS and TLS; the proxy
        // receives the request line with the real Pocket Casts host in it.
        MockWebServer().use { server ->
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setResponseCode(200).setBody("")
            }
            server.start()
            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", server.port))

            for ((clientName, interceptorList) in lists) {
                for (host in pocketCastsHosts) {
                    val client = OkHttpClient.Builder()
                        .addInterceptors(interceptorList)
                        .proxy(proxy)
                        .build()
                    val request = Request.Builder()
                        .url("http://$host/files/url/token/episode-uuid".toHttpUrl())
                        .build()

                    client.newCall(request).execute()
                        .use { response -> assertEquals(200, response.code) }

                    val seen = server.takeRequest(5, TimeUnit.SECONDS)
                    assertTrue("$clientName client: no request reached the network for $host", seen != null)
                    assertNull(
                        "$clientName client sent an Authorization header to $host",
                        seen!!.getHeader("Authorization"),
                    )
                }
            }
        }
    }

    @Test
    fun `the auris origin still gets the token, so the interceptor is armed`() {
        val seeingNetwork = RecordingInterceptor()
        val client = OkHttpClient.Builder()
            .addInterceptor(AurisTokenInterceptor(tokenHandler, listOf(AURIS_ORIGIN)))
            .addInterceptor(seeingNetwork)
            .build()

        client.newCall(
            Request.Builder().url("$AURIS_ORIGIN/api/v1/cloud/route".toHttpUrl()).build(),
        ).execute().use { response -> assertEquals(200, response.code) }

        assertEquals(
            "Bearer auris-access-token",
            seeingNetwork.requests.single().header("Authorization"),
        )
    }

    @Test
    fun `the build's token origins list only the Auris origins`() {
        // The list is a build input (root build.gradle.kts); an entry is a host that receives our
        // bearer. Anything that is not the Auris API host is a leak waiting to happen, so the
        // list is compared exactly, not by substring.
        val origins = BuildConfig.AURIS_TOKEN_ORIGINS.split(",").map(String::trim).filter(String::isNotEmpty)
        assertTrue(
            "unexpected token origins: $origins",
            origins.all { it in AURIS_ORIGINS },
        )
        assertTrue(
            "the account base must be an Auris origin: ${BuildConfig.AURIS_ACCOUNT_BASE_URL} in $origins",
            BuildConfig.AURIS_ACCOUNT_BASE_URL.trimEnd('/') in origins,
        )
    }

    private class FakeTokenHandler(private val token: AccessToken?) : TokenHandler {
        override suspend fun getAccessToken(): AccessToken? = token

        override fun invalidateAccessToken() = Unit
    }

    /** Stands in for the network: records what actually leaves the chain and answers 200. */
    private class RecordingInterceptor : Interceptor {
        val requests = mutableListOf<Request>()

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            requests += request
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("".toResponseBody("application/json".toMediaType()))
                .build()
        }
    }

    private companion object {
        // The same pair the root build lists for the shipping and staging Auris APIs; the
        // debug-family build derives its list from them.
        val AURIS_ORIGINS = setOf("https://api.auris.fm", "https://api-staging.auris.fm")
        const val AURIS_ORIGIN = "http://127.0.0.1:38999"
    }
}
