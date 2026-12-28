package au.com.shiftyjelly.pocketcasts.servers.interceptors

import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test

/**
 * The watcher for the server's 403 terms_outdated answer (docs/specs/accounts.md#accounts): the
 * needle fires the signal, other 403 bodies do not, and the response stays fully readable by the
 * real consumer — the interceptor only ever peeks.
 */
class AurisTermsOutdatedInterceptorTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun client(signalled: AtomicInteger): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(AurisTermsOutdatedInterceptor { signalled.incrementAndGet() })
        .build()

    @Test
    fun `a 403 naming terms_outdated signals`() {
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"terms_outdated"}"""))
        val signalled = AtomicInteger(0)

        client(signalled).newCall(Request.Builder().url(server.url("/api/v1/sync")).build()).execute().use { response ->
            assertEquals(403, response.code)
        }

        assertEquals(1, signalled.get())
    }

    @Test
    fun `a 403 about something else does not signal`() {
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"not_shared"}"""))
        val signalled = AtomicInteger(0)

        client(signalled).newCall(Request.Builder().url(server.url("/api/v1/sync")).build()).execute().use { response ->
            assertEquals(403, response.code)
        }

        assertEquals(0, signalled.get())
    }

    @Test
    fun `the body stays readable downstream`() {
        val body = """{"error":"terms_outdated","message":"accept the current terms"}"""
        server.enqueue(MockResponse().setResponseCode(403).setBody(body))
        val signalled = AtomicInteger(0)

        client(signalled).newCall(Request.Builder().url(server.url("/api/v1/sync")).build()).execute().use { response ->
            assertEquals("the peek must not consume the body", body, response.body.string())
            assertFalse(response.isSuccessful)
        }
    }
}
