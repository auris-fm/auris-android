package au.com.shiftyjelly.pocketcasts.servers.interceptors

import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.servers.BuildConfig
import au.com.shiftyjelly.pocketcasts.servers.sync.TokenHandler
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The Pocket Casts API calls are gone: password login, files, subscription, promo, referral,
 * Sonos and device pairing all carried our account bearer to `api.pocketcasts.com`. Whatever
 * else a Pocket Casts host is still asked (artwork, transcripts, a redirect), it is asked
 * without an Authorization header.
 *
 * The interceptor is driven directly with a recording chain, so the request it decides on has
 * the Pocket Casts host name and nothing leaves the machine.
 */
@RunWith(RobolectricTestRunner::class)
class NoAuthorizationToPocketCastsHostsTest {

    private val pocketCastsHosts = listOf(
        "api.pocketcasts.com",
        "refresh.pocketcasts.com",
        "cache.pocketcasts.com",
        "static.pocketcasts.com",
    )

    private val tokenHandler = FakeTokenHandler(AccessToken("auris-access-token"))

    private val interceptor = AurisTokenInterceptor(tokenHandler, listOf(AURIS_ORIGIN))

    @Test
    fun `no request to a Pocket Casts host carries our authorization`() {
        for (host in pocketCastsHosts) {
            val chain = RecordingChain(
                Request.Builder().url("http://$host/v1/test".toHttpUrl()).build(),
            )

            interceptor.intercept(chain)

            assertNull(
                "no bearer reaches $host: ${chain.forwarded.single().header("Authorization")}",
                chain.forwarded.single().header("Authorization"),
            )
        }
    }

    @Test
    fun `the auris origin still gets the token, so the interceptor is armed`() {
        val chain = RecordingChain(
            Request.Builder().url("$AURIS_ORIGIN/api/v1/cloud/route".toHttpUrl()).build(),
        )

        interceptor.intercept(chain)

        assertEquals(
            "Bearer auris-access-token",
            chain.forwarded.single().header("Authorization"),
        )
    }

    @Test
    fun `the build's token origins do not include a Pocket Casts host`() {
        val origins = BuildConfig.AURIS_TOKEN_ORIGINS.split(",").map(String::trim)
        assertTrue(
            "no pocketcasts host may carry our bearer: $origins",
            origins.none { it.contains("pocketcasts.com") },
        )
    }

    private class FakeTokenHandler(private val token: AccessToken?) : TokenHandler {
        override suspend fun getAccessToken(): AccessToken? = token

        override fun invalidateAccessToken() = Unit
    }

    private class RecordingChain(private val request: Request) : okhttp3.Interceptor.Chain {
        val forwarded = mutableListOf<Request>()

        override fun request(): Request = request

        override fun proceed(request: Request): Response {
            forwarded += request
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("".toResponseBody("application/json".toMediaType()))
                .build()
        }

        private fun unsupported(): Nothing = throw UnsupportedOperationException("not used")
        override fun call(): okhttp3.Call = unsupported()
        override fun connection(): okhttp3.Connection? = null
        override fun connectTimeoutMillis(): Int = 10_000
        override fun withConnectTimeout(timeout: Int, unit: TimeUnit): okhttp3.Interceptor.Chain = this
        override fun readTimeoutMillis(): Int = 10_000
        override fun withReadTimeout(timeout: Int, unit: TimeUnit): okhttp3.Interceptor.Chain = this
        override fun writeTimeoutMillis(): Int = 10_000
        override fun withWriteTimeout(timeout: Int, unit: TimeUnit): okhttp3.Interceptor.Chain = this
        override fun withDns(dns: okhttp3.Dns): okhttp3.Interceptor.Chain = this
        override fun withSocketFactory(socketFactory: javax.net.SocketFactory): okhttp3.Interceptor.Chain = this
        override fun withRetryOnConnectionFailure(retryOnConnectionFailure: Boolean): okhttp3.Interceptor.Chain = this
        override fun withAuthenticator(authenticator: okhttp3.Authenticator): okhttp3.Interceptor.Chain = this
        override fun withCookieJar(cookieJar: okhttp3.CookieJar): okhttp3.Interceptor.Chain = this
        override fun withCache(cache: okhttp3.Cache?): okhttp3.Interceptor.Chain = this
        override fun withProxy(proxy: java.net.Proxy?): okhttp3.Interceptor.Chain = this
        override fun withProxySelector(proxySelector: java.net.ProxySelector): okhttp3.Interceptor.Chain = this
        override fun withProxyAuthenticator(proxyAuthenticator: okhttp3.Authenticator): okhttp3.Interceptor.Chain = this
        override fun withSslSocketFactory(sslSocketFactory: javax.net.ssl.SSLSocketFactory?, x509TrustManager: javax.net.ssl.X509TrustManager?): okhttp3.Interceptor.Chain = this
        override fun withHostnameVerifier(hostnameVerifier: javax.net.ssl.HostnameVerifier): okhttp3.Interceptor.Chain = this
        override fun withCertificatePinner(certificatePinner: okhttp3.CertificatePinner): okhttp3.Interceptor.Chain = this
        override fun withConnectionPool(connectionPool: okhttp3.ConnectionPool): okhttp3.Interceptor.Chain = this
        override val followSslRedirects: Boolean get() = true
        override val followRedirects: Boolean get() = true
        override val dns: okhttp3.Dns get() = unsupported()
        override val socketFactory: javax.net.SocketFactory get() = unsupported()
        override val retryOnConnectionFailure: Boolean get() = true
        override val authenticator: okhttp3.Authenticator get() = unsupported()
        override val cookieJar: okhttp3.CookieJar get() = unsupported()
        override val cache: okhttp3.Cache? get() = null
        override val proxy: java.net.Proxy? get() = null
        override val proxySelector: java.net.ProxySelector get() = unsupported()
        override val proxyAuthenticator: okhttp3.Authenticator get() = unsupported()
        override val sslSocketFactoryOrNull: javax.net.ssl.SSLSocketFactory? get() = null
        override val x509TrustManagerOrNull: javax.net.ssl.X509TrustManager? get() = null
        override val hostnameVerifier: javax.net.ssl.HostnameVerifier get() = unsupported()
        override val certificatePinner: okhttp3.CertificatePinner get() = unsupported()
        override val connectionPool: okhttp3.ConnectionPool get() = unsupported()
        override val eventListener: okhttp3.EventListener get() = unsupported()
    }

    private companion object {
        // An Auris origin the interceptor is armed for: not a Pocket Casts host.
        const val AURIS_ORIGIN = "http://127.0.0.1:38999"
    }
}
