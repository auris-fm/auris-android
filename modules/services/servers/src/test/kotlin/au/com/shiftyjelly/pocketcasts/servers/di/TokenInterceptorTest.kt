package au.com.shiftyjelly.pocketcasts.servers.di

import android.accounts.AuthenticatorException
import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.servers.BuildConfig
import au.com.shiftyjelly.pocketcasts.servers.sync.TokenHandler
import au.com.shiftyjelly.pocketcasts.servers.sync.exception.RefreshTokenExpiredException
import au.com.shiftyjelly.pocketcasts.servers.sync.getAccessTokenBlocking
import au.com.shiftyjelly.pocketcasts.sharedtest.InMemoryFeatureFlagRule
import au.com.shiftyjelly.pocketcasts.utils.featureflag.Feature
import au.com.shiftyjelly.pocketcasts.utils.featureflag.FeatureFlag
import java.io.IOException
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.util.ArrayDeque
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TokenInterceptorTest {
    private val mockOrigin = "http://127.0.0.1:${System.getProperty("aurisTokenTestPort") ?: "38999"}"

    @get:Rule
    val server = MockWebServer().apply {
        start(InetAddress.getByName("127.0.0.1"), mockOrigin.substringAfterLast(':').toInt())
    }

    private fun url(path: String) = ("http://127.0.0.1:${server.port}$path").toHttpUrl()

    @get:Rule
    val featureFlagRule = InMemoryFeatureFlagRule()

    @Test
    fun `adds authorization header when token is available`() {
        val tokenHandler = FakeTokenHandler(TokenResult.Token(AccessToken("access-token")))
        val client = newClient(tokenHandler)
        server.enqueue(MockResponse())

        client.newCall(Request.Builder().url(url("/podcasts/search")).build()).execute().use { response ->
            assertEquals(HttpURLConnection.HTTP_OK, response.code)
        }

        val request = server.takeRequest(5, TimeUnit.SECONDS)
        assertEquals("Bearer access-token", request?.getHeader("Authorization"))
    }

    @Test
    fun `does not ask for token on unauthenticated endpoints`() {
        val tokenHandler = FakeTokenHandler(TokenResult.Token(AccessToken("access-token")))
        val client = newClient(tokenHandler)
        server.enqueue(MockResponse())

        client.newCall(Request.Builder().url(url("/security/token")).build()).execute().use { response ->
            assertEquals(HttpURLConnection.HTTP_OK, response.code)
        }

        val request = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertNull(request.getHeader("Authorization"))
        assertEquals(0, tokenHandler.getAccessTokenCalls)
    }

    @Test
    fun `fails the call when refresh token has expired and fallback is disabled`() {
        FeatureFlag.setEnabled(Feature.INTERCEPTOR_REFRESH_TOKEN_FALLBACK, false)
        val tokenHandler = FakeTokenHandler(TokenResult.Expired)
        val client = newClient(tokenHandler)
        server.enqueue(MockResponse())

        val exception = assertThrows(IOException::class.java) {
            client.newCall(Request.Builder().url(url("/podcasts/search")).build()).execute()
        }
        assertTrue(exception.cause is RefreshTokenExpiredException)
        assertEquals(1, tokenHandler.getAccessTokenCalls)
    }

    @Test
    fun `continues without authorization when refresh token has expired and fallback is enabled`() {
        FeatureFlag.setEnabled(Feature.INTERCEPTOR_REFRESH_TOKEN_FALLBACK, true)
        val tokenHandler = FakeTokenHandler(TokenResult.Expired)
        val client = newClient(tokenHandler)
        server.enqueue(MockResponse())

        client.newCall(Request.Builder().url(url("/podcasts/search")).build()).execute().use { response ->
            assertEquals(HttpURLConnection.HTTP_OK, response.code)
        }

        val request = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertNull(request.getHeader("Authorization"))
        assertEquals(1, tokenHandler.getAccessTokenCalls)
    }

    @Test
    fun `fails the call when refreshed token has expired and fallback is disabled`() {
        FeatureFlag.setEnabled(Feature.INTERCEPTOR_REFRESH_TOKEN_FALLBACK, false)
        val tokenHandler = FakeTokenHandler(
            TokenResult.Token(AccessToken("expired-access-token")),
            TokenResult.Expired,
        )
        val client = newClient(tokenHandler)
        server.enqueue(MockResponse().setResponseCode(HttpURLConnection.HTTP_UNAUTHORIZED))

        val exception = assertThrows(IOException::class.java) {
            client.newCall(Request.Builder().url(url("/podcasts/search")).build()).execute()
        }
        assertTrue(exception.cause is RefreshTokenExpiredException)

        val firstRequest = server.takeRequest(5, TimeUnit.SECONDS)
        assertEquals("Bearer expired-access-token", firstRequest?.getHeader("Authorization"))
        assertEquals(2, tokenHandler.getAccessTokenCalls)
        assertTrue(tokenHandler.invalidatedAccessToken)
    }

    @Test
    fun `hands back the refusal when the refresh produced nothing new`() {
        FeatureFlag.setEnabled(Feature.INTERCEPTOR_REFRESH_TOKEN_FALLBACK, true)
        val tokenHandler = FakeTokenHandler(
            TokenResult.Token(AccessToken("expired-access-token")),
            TokenResult.Expired,
        )
        val client = newClient(tokenHandler)
        server.enqueue(MockResponse().setResponseCode(HttpURLConnection.HTTP_UNAUTHORIZED))

        // The refresh after the 401 produced no token: re-sending would go out without a bearer,
        // or with the token the server just refused, so the original 401 is the answer.
        client.newCall(Request.Builder().url(url("/podcasts/search")).build()).execute().use { response ->
            assertEquals(HttpURLConnection.HTTP_UNAUTHORIZED, response.code)
        }

        val firstRequest = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("Bearer expired-access-token", firstRequest.getHeader("Authorization"))
        assertEquals("one request, not a retry that cannot succeed", 1, server.requestCount)
        assertEquals(2, tokenHandler.getAccessTokenCalls)
        assertTrue(tokenHandler.invalidatedAccessToken)
    }

    @Test
    fun `a refresh that returns the refused token itself does not retry`() {
        FeatureFlag.setEnabled(Feature.INTERCEPTOR_REFRESH_TOKEN_FALLBACK, true)
        val refused = AccessToken("expired-access-token")
        // The refresh "succeeded" but handed back the very token the server refused.
        val tokenHandler = FakeTokenHandler(
            TokenResult.Token(refused),
            TokenResult.Token(refused),
        )
        val client = newClient(tokenHandler)
        server.enqueue(MockResponse().setResponseCode(HttpURLConnection.HTTP_UNAUTHORIZED))

        client.newCall(Request.Builder().url(url("/podcasts/search")).build()).execute().use { response ->
            assertEquals(HttpURLConnection.HTTP_UNAUTHORIZED, response.code)
        }

        val firstRequest = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("Bearer expired-access-token", firstRequest.getHeader("Authorization"))
        assertEquals("one request: re-sending the refused token cannot succeed", 1, server.requestCount)
    }

    @Test
    fun `fails the async call without crashing when the authenticator cannot be bound`() {
        val bindFailure = AuthenticatorException("bind failure")
        val tokenHandler = FakeTokenHandler(TokenResult.Failure(bindFailure))

        val failure = enqueueAndAwaitFailure(tokenHandler)

        assertSame(bindFailure, failure.cause)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `fails the async call without crashing when the authenticator cannot be bound after unauthorized`() {
        val bindFailure = AuthenticatorException("bind failure")
        val tokenHandler = FakeTokenHandler(
            TokenResult.Token(AccessToken("expired-access-token")),
            TokenResult.Failure(bindFailure),
        )
        server.enqueue(MockResponse().setResponseCode(HttpURLConnection.HTTP_UNAUTHORIZED))

        val failure = enqueueAndAwaitFailure(tokenHandler)

        assertSame(bindFailure, failure.cause)
        assertEquals(1, server.requestCount)
        assertTrue(tokenHandler.invalidatedAccessToken)
    }

    @Test
    fun `keeps the interrupt flag when reading the token is interrupted`() {
        val tokenHandler = FakeTokenHandler(TokenResult.Failure(InterruptedException()))

        try {
            assertThrows(InterruptedIOException::class.java) {
                tokenHandler.getAccessTokenBlocking()
            }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    private fun enqueueAndAwaitFailure(tokenHandler: TokenHandler): IOException {
        val uncaughtExceptions = CopyOnWriteArrayList<Throwable>()
        val dispatcherThreads = CopyOnWriteArrayList<Thread>()
        val executor = Executors.newCachedThreadPool { runnable ->
            Thread(runnable).apply {
                setUncaughtExceptionHandler { _, throwable -> uncaughtExceptions += throwable }
                dispatcherThreads += this
            }
        }
        val client = newClient(tokenHandler).newBuilder()
            .dispatcher(Dispatcher(executor))
            .build()
        val failure = CompletableFuture<IOException>()

        client.newCall(Request.Builder().url(url("/podcasts/search")).build()).enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    failure.complete(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.close()
                    failure.completeExceptionally(AssertionError("Expected the call to fail"))
                }
            },
        )

        val exception = failure.get(5, TimeUnit.SECONDS)
        executor.shutdown()
        dispatcherThreads.forEach { it.join(TimeUnit.SECONDS.toMillis(5)) }
        assertEquals(emptyList<Throwable>(), uncaughtExceptions)
        return exception
    }

    private fun newClient(tokenHandler: TokenHandler): OkHttpClient {
        // The test build lists the mock server's origin, so requests to it are Auris API requests.
        return OkHttpClient.Builder()
            .addInterceptor(au.com.shiftyjelly.pocketcasts.servers.interceptors.AurisTokenInterceptor(tokenHandler, listOf(mockOrigin)))
            .build()
    }

    private class FakeTokenHandler(
        vararg results: TokenResult,
    ) : TokenHandler {
        private val results = ArrayDeque<TokenResult>().apply { addAll(results.toList()) }

        var getAccessTokenCalls = 0
            private set

        var invalidatedAccessToken = false
            private set

        override suspend fun getAccessToken(): AccessToken? {
            getAccessTokenCalls++
            check(results.isNotEmpty()) { "No token result configured" }
            return when (val result = results.removeFirst()) {
                TokenResult.Expired -> throw RefreshTokenExpiredException()
                is TokenResult.Failure -> throw result.exception
                is TokenResult.Token -> result.accessToken
            }
        }

        override fun invalidateAccessToken() {
            invalidatedAccessToken = true
        }
    }

    private sealed class TokenResult {
        data class Token(val accessToken: AccessToken?) : TokenResult()
        object Expired : TokenResult()
        data class Failure(val exception: Exception) : TokenResult()
    }
}
