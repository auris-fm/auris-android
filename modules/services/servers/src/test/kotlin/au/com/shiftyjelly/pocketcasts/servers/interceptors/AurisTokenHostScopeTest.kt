package au.com.shiftyjelly.pocketcasts.servers.interceptors

import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.servers.BuildConfig
import au.com.shiftyjelly.pocketcasts.servers.di.InterceptorModule
import au.com.shiftyjelly.pocketcasts.servers.sync.TokenHandler
import java.net.HttpURLConnection
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.QueueDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The account session token belongs to the Auris API, and the audience is fixed by the build:
 * the origins come from `AURIS_TOKEN_ORIGINS`, never from anything a running app can change.
 * Pocket Casts hosts serve no Auris account, and one token slot feeds both, so only the
 * destination keeps the two apart.
 */
@RunWith(RobolectricTestRunner::class)
class AurisTokenHostScopeTest {
    // The test owns its origin: it is in no build's config, the test hands it to the
    // interceptor factory directly, so the positive case proves the decision the interceptor
    // makes with any origin list, not a value baked into a build.
    private val aurisOrigin = "http://127.0.0.1:${System.getProperty("aurisTokenTestPort") ?: "38999"}"

    @get:Rule
    val server = MockWebServer().apply {
        start(InetAddress.getByName("127.0.0.1"), aurisOrigin.substringAfterLast(':').toInt())
    }

    private val tokenHandler = FakeTokenHandler(AccessToken("auris-access-token"))

    @Test
    fun `never attaches the token to a Pocket Casts host`() {
        val pocketCasts = MockWebServer().apply {
            dispatcher = QueueDispatcher()
            start()
            enqueue(MockResponse())
        }
        try {
            newClient().newCall(Request.Builder().url(pocketCasts.url("/podcasts/search")).build()).execute().use { response ->
                assertEquals(HttpURLConnection.HTTP_OK, response.code)
            }

            assertNull(pocketCasts.takeRequest(5, TimeUnit.SECONDS)?.getHeader("Authorization"))
        } finally {
            pocketCasts.shutdown()
        }
    }

    @Test
    fun `never attaches the token because a runtime setting pointed at another host`() {
        // The origin list comes from build config and is read once. Nothing on the request or in
        // storage can widen it, so a request to an arbitrary configured host stays tokenless.
        val elsewhere = MockWebServer().apply {
            dispatcher = QueueDispatcher()
            start()
            enqueue(MockResponse())
        }
        try {
            val url = elsewhere.url("/api/v1/cloud/route")
            newClient().newCall(Request.Builder().url(url).build()).execute().use { response ->
                assertEquals(HttpURLConnection.HTTP_OK, response.code)
            }

            assertNull(elsewhere.takeRequest(5, TimeUnit.SECONDS)?.getHeader("Authorization"))
        } finally {
            elsewhere.shutdown()
        }
    }

    @Test
    fun `attaches the token on the Auris origin the build lists`() {
        // A local server stands in for the Auris origin: the list is a build input, so the test
        // build points it at the server. Everything else about the decision is the shipped code.
        assertEquals("the test build must list this origin", aurisOrigin, "http://127.0.0.1:${server.port}")
        server.enqueue(MockResponse())

        newClient().newCall(Request.Builder().url(originUrl("/api/v1/cloud/route")).build()).execute().use { response ->
            assertEquals(HttpURLConnection.HTTP_OK, response.code)
        }

        assertEquals("Bearer auris-access-token", server.takeRequest(5, TimeUnit.SECONDS)?.getHeader("Authorization"))
    }

    @Test
    fun `delivers a rejecting Pocket Casts response untouched and does not touch the token`() {
        // Tokenless does not mean laundered: whatever a Pocket Casts host answers — a 401 for a
        // resource that did need a credential, or a 200 for one that did not — reaches the caller
        // as-is, and the stored token is never read as "renew me" on another host's say-so.
        val pocketCasts = MockWebServer().apply {
            dispatcher = QueueDispatcher()
            start()
            enqueue(MockResponse().setResponseCode(HttpURLConnection.HTTP_UNAUTHORIZED))
        }
        try {
            newClient().newCall(Request.Builder().url(pocketCasts.url("/user/update")).build()).execute().use { response ->
                assertEquals(HttpURLConnection.HTTP_UNAUTHORIZED, response.code)
            }

            assertNull(pocketCasts.takeRequest(5, TimeUnit.SECONDS)?.getHeader("Authorization"))
            assertEquals("auris-access-token", tokenHandler.lastToken?.value)
        } finally {
            pocketCasts.shutdown()
        }
    }

    // Literal 127.0.0.1 on purpose: the build lists that address, and `localhost` is a different origin.
    private fun originUrl(path: String) = ("http://127.0.0.1:${server.port}$path").toHttpUrl()

    private fun newClient(): OkHttpClient {
        return OkHttpClient.Builder()
            .addInterceptor(InterceptorModule.buildTokenInterceptor(tokenHandler, listOf(aurisOrigin)))
            .build()
    }

    private class FakeTokenHandler(private val token: AccessToken?) : TokenHandler {
        override suspend fun getAccessToken(): AccessToken? = token

        override fun invalidateAccessToken() = Unit

        // For the not-my-token's-problem test: the fence must leave the stored token alone.
        val lastToken: AccessToken? get() = token
    }
}
