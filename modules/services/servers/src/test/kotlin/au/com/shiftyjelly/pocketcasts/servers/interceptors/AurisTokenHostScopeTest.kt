package au.com.shiftyjelly.pocketcasts.servers.interceptors

import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.gateway.GatewayUrlProvider
import au.com.shiftyjelly.pocketcasts.servers.di.InterceptorModule
import au.com.shiftyjelly.pocketcasts.servers.sync.TokenHandler
import java.net.HttpURLConnection
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The account session token belongs to the Auris API. Pocket Casts hosts serve no Auris
 * account, so a request to one must never carry it — the two audiences share a single
 * token slot, and only the host tells them apart.
 */
@RunWith(RobolectricTestRunner::class)
class AurisTokenHostScopeTest {
    @get:Rule
    val server = MockWebServer()

    private val tokenHandler = FakeTokenHandler(AccessToken("auris-access-token"))

    @Test
    fun `attaches the token to a request for the Auris API host`() {
        val aurisUrl = server.url("/api/v1/cloud/anything")
        val client = newClient(aurisApiUrl = aurisUrl)
        server.enqueue(MockResponse())

        client.newCall(Request.Builder().url(aurisUrl).build()).execute().use { response ->
            assertEquals(HttpURLConnection.HTTP_OK, response.code)
        }

        assertEquals("Bearer auris-access-token", server.takeRequest(5, TimeUnit.SECONDS)?.getHeader("Authorization"))
    }

    @Test
    fun `never attaches the token to a non-Auris host`() {
        // The interceptor decides by host, so the request target and the token's audience
        // must be different servers for this to prove anything.
        val pocketCasts = MockWebServer().apply { start() }
        try {
            val client = newClient(aurisApiUrl = server.url("/"))
            pocketCasts.enqueue(MockResponse())

            client.newCall(Request.Builder().url(pocketCasts.url("/podcasts/search")).build()).execute().use { response ->
                assertEquals(HttpURLConnection.HTTP_OK, response.code)
            }

            assertNull(pocketCasts.takeRequest(5, TimeUnit.SECONDS)?.getHeader("Authorization"))
        } finally {
            pocketCasts.shutdown()
        }
    }

    @Test
    fun `never attaches the token to a same-host request on another port`() {
        val other = MockWebServer().apply { start() }
        try {
            // Different port is a different origin; a hostname-only check would let it through.
            val client = newClient(aurisApiUrl = server.url("/"))
            other.enqueue(MockResponse())

            client.newCall(Request.Builder().url(other.url("/podcasts/search")).build()).execute().use { response ->
                assertEquals(HttpURLConnection.HTTP_OK, response.code)
            }

            assertNull(other.takeRequest(5, TimeUnit.SECONDS)?.getHeader("Authorization"))
        } finally {
            other.shutdown()
        }
    }

    private fun newClient(aurisApiUrl: HttpUrl): OkHttpClient {
        return OkHttpClient.Builder()
            .addInterceptor(InterceptorModule.provideTokenInterceptor(tokenHandler, FixedGatewayUrlProvider(aurisApiUrl)))
            .build()
    }

    private class FixedGatewayUrlProvider(private val apiUrl: HttpUrl) : GatewayUrlProvider {
        override fun configuredGatewayUrl() = apiUrl.toString()
        override fun isDirectUpstreamForced() = false
        override fun isCutoverActive() = true
        override fun serverMainUrl() = apiUrl.toString()
        override fun serverApiUrl() = apiUrl.toString()
        override fun serverCacheUrl() = apiUrl.toString()
        override fun serverStaticUrl() = apiUrl.toString()
        override fun serverSharingUrl() = apiUrl.toString()
        override fun serverListUrl() = apiUrl.toString()
        override fun searchApiUrl() = apiUrl.toString()
        override fun webFeedsApiUrl() = apiUrl.toString()
    }

    private class FakeTokenHandler(private val token: AccessToken?) : TokenHandler {
        override suspend fun getAccessToken(): AccessToken? = token

        override fun invalidateAccessToken() = Unit
    }
}
