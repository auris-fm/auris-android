package au.com.shiftyjelly.pocketcasts.repositories.cloud

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Token provider postures (task #33 client half): single-flight refresh, an
 * expiry skew, re-acquire on a 401, and fail-closed in every other case.
 */
class AurisTokenProviderTest {

    private fun tokensResponse(access: String, refresh: String? = "r-1", expiresIn: Long = 900): String = """{"access_token":"$access","token_type":"Bearer","expires_in":$expiresIn,"refresh_token":${refresh?.let { "\"$it\"" } ?: "null"}}"""

    private class FakeCredential(var value: String?) : AurisAccountCredentialProviding {
        var calls = 0
        override fun credential(): String? {
            calls += 1
            return value
        }
    }

    @Test
    fun `a token is never served once the account's credential is gone`() = runTest {
        // The sign-out question (reviewer delta ab87bc815e): the Auris bearer is minted from the
        // account session's refresh token, so with that credential gone the provider fails closed.
        // Voice sharing must not describe its pending-off attempt as guaranteed at sign-out.
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse().setResponseCode(200).setBody(tokensResponse("access-1"))
            }
            server.start()
            val credential = FakeCredential("pc-session")
            val provider = AurisTokenProvider(
                clientProvider = { AurisAuthClient(server.url("/").toString().trimEnd('/')) },
                credentialProvider = credential,
            )
            assertEquals("a signed-in account mints normally", "access-1", provider.currentToken())

            credential.value = null // sign-out removes the account's session refresh token
            assertNull("no credential means no token", provider.currentToken())
            assertNull("and the synchronous cache read agrees", provider.peekCurrentToken())
        }
    }

    @Test
    fun `a forced refresh answered inconclusively keeps the still-valid token`() = runTest {
        MockWebServer().use { server ->
            var responses = 0
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    responses++
                    return if (responses == 1) {
                        MockResponse().setResponseCode(200).setBody(tokensResponse("access-1", expiresIn = 60))
                    } else {
                        // Upstream is unwell: inconclusive, not a rejection.
                        MockResponse().setResponseCode(503)
                    }
                }
            }
            server.start()

            val provider = AurisTokenProvider(
                clientProvider = { AurisAuthClient(server.url("/").toString().trimEnd('/')) },
                credentialProvider = FakeCredential("pc-session"),
            )

            assertEquals("access-1", provider.currentToken())
            // The route refused what we hold, so we ask for a replacement and upstream cannot say:
            // the token we have is still inside its lifetime and must survive the attempt. A
            // cache-clear here would discard it and fail every path closed until the service returns.
            provider.refreshToken()
            assertEquals("access-1", provider.currentToken())
        }
    }

    @Test
    fun `refreshToken re-acquires even while the cached token is still fresh`() = runTest {
        MockWebServer().use { server ->
            val minted = AtomicInteger(0)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = MockResponse()
                    .setResponseCode(200)
                    .setBody(tokensResponse("access-${minted.incrementAndGet()}"))
            }
            server.start()

            val provider = AurisTokenProvider(
                clientProvider = { AurisAuthClient(server.url("/").toString().trimEnd('/')) },
                credentialProvider = FakeCredential("pc-session"),
            )

            // Warm the cache: the second call is served from it, so only one exchange has happened.
            assertEquals("access-1", provider.currentToken())
            assertEquals("access-1", provider.currentToken())
            assertEquals(1, server.requestCount)

            // refreshToken exists for the case where the route has told us the cached token is bad,
            // so a still-fresh cache must not satisfy it.
            provider.refreshToken()
            // Read it the way a caller does: the contract is about what currentToken serves next.
            assertEquals("access-2", provider.currentToken())
            assertEquals(2, server.requestCount)

            // And the replacement is what later calls serve.
            assertEquals("access-2", provider.currentToken())
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun `exchanges the credential once and caches the access token`() = runTest {
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = MockResponse()
                    .setResponseCode(200)
                    .setBody(tokensResponse("access-1"))
            }
            server.start()

            val credential = FakeCredential("pc-session")
            val provider = AurisTokenProvider(
                clientProvider = { AurisAuthClient(server.url("/").toString().trimEnd('/')) },
                credentialProvider = credential,
            )

            assertEquals("access-1", provider.currentToken())
            assertEquals("access-1", provider.currentToken())
            // The cached token is reused: exactly one exchange reached the server.
            assertEquals(1, server.requestCount)
            // The credential is consulted on every call (that is what makes a
            // logout or account switch visible), so the read count grows with
            // calls; what must not grow is the number of exchanges above.
            assertTrue(credential.calls >= 2)
        }
    }

    @Test
    fun `an expired cached token is refreshed exactly once, single-flight`() = runTest {
        val refreshCalls = AtomicInteger()
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return if (path.contains("/auth/refresh")) {
                        refreshCalls.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(tokensResponse("access-2", "r-2"))
                    } else {
                        MockResponse().setResponseCode(200).setBody(tokensResponse("access-1", "r-1", expiresIn = 0))
                    }
                }
            }
            server.start()

            val provider = AurisTokenProvider(
                clientProvider = { AurisAuthClient(server.url("/").toString().trimEnd('/')) },
                credentialProvider = FakeCredential("pc-session"),
            )

            // First token has expires_in = 0, so it is stale immediately.
            assertEquals("access-1", provider.currentToken())

            // Concurrent callers must share one refresh (a double refresh would
            // rotate twice and revoke the chain).
            val results = (1..8).map { async { provider.currentToken() } }.awaitAll()

            assertTrue(results.all { it == "access-2" })
            assertEquals(1, refreshCalls.get())
        }
    }

    @Test
    fun `an exchange that lands after an account switch is not returned or cached`() = runTest {
        var exchangeCalls = 0
        lateinit var credential: FakeCredential
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    exchangeCalls += 1
                    if (exchangeCalls > 1) {
                        return MockResponse().setResponseCode(200).setBody(tokensResponse("access-b", "r-b"))
                    }
                    // The account changes while this first request is in flight.
                    credential.value = "pc-session-b"
                    return MockResponse().setResponseCode(200).setBody(tokensResponse("access-a", "r-a"))
                }
            }
            server.start()

            credential = FakeCredential("pc-session-a")
            val provider = AurisTokenProvider(
                clientProvider = { AurisAuthClient(server.url("/").toString().trimEnd('/')) },
                credentialProvider = credential,
            )

            // The exchange minted for the account that is no longer signed in:
            // handing it to this turn, or caching it, would be a cross-account
            // leak (the token in hand is B's, stamped with A's identity).
            assertNull(provider.currentToken())

            // The next call acquires for the account that is actually signed in.
            assertEquals("access-b", provider.currentToken())
            assertEquals(2, exchangeCalls)
        }
    }

    @Test
    fun `a logout during an in-flight exchange re-acquires rather than returning the old token`() = runTest {
        var exchangeCalls = 0
        lateinit var credential: FakeCredential
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    exchangeCalls += 1
                    // Signed out while the request is in flight.
                    credential.value = null
                    return MockResponse().setResponseCode(200).setBody(tokensResponse("access-1", "r-1"))
                }
            }
            server.start()

            credential = FakeCredential("pc-session")
            val provider = AurisTokenProvider(
                clientProvider = { AurisAuthClient(server.url("/").toString().trimEnd('/')) },
                credentialProvider = credential,
            )

            assertNull(provider.currentToken())

            // Still signed out: nothing to acquire, and no request is made.
            assertNull(provider.currentToken())
            assertEquals(1, exchangeCalls)
        }
    }

    @Test
    fun `a token minted for one environment is not replayed to another`() = runTest {
        MockWebServer().use { first ->
            MockWebServer().use { second ->
                first.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = MockResponse()
                        .setResponseCode(200)
                        .setBody(tokensResponse("access-first"))
                }
                second.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = MockResponse()
                        .setResponseCode(200)
                        .setBody(tokensResponse("access-second"))
                }
                first.start()
                second.start()

                // The environment the app points at can change under us (a
                // repointed gateway). The client is resolved per call.
                var origin = first.url("/").toString().trimEnd('/')
                val provider = AurisTokenProvider(
                    clientProvider = { AurisAuthClient(origin) },
                    credentialProvider = FakeCredential("pc-session"),
                )

                assertEquals("access-first", provider.currentToken())

                // Same account, different environment: the cached token was
                // issued by the first origin and must not be sent to the second.
                origin = second.url("/").toString().trimEnd('/')
                assertEquals("access-second", provider.currentToken())
                assertEquals(1, second.requestCount)
            }
        }
    }

    @Test
    fun `a logout stops the cached token being served`() = runTest {
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = MockResponse()
                    .setResponseCode(200)
                    .setBody(tokensResponse("access-1"))
            }
            server.start()

            val credential = FakeCredential("pc-session")
            val provider = AurisTokenProvider(
                clientProvider = { AurisAuthClient(server.url("/").toString().trimEnd('/')) },
                credentialProvider = credential,
            )

            assertEquals("access-1", provider.currentToken())

            // Signed out: the token we hold belongs to an account that is gone.
            credential.value = null
            assertNull(provider.currentToken())
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun `the fail-closed synchronous peek refuses a stale or switched identity`() = runTest {
        MockWebServer().use { server ->
            var exchangeCalls = 0
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    exchangeCalls += 1
                    return MockResponse().setResponseCode(200)
                        .setBody(tokensResponse("access-$exchangeCalls", "r-$exchangeCalls"))
                }
            }
            server.start()

            val credential = FakeCredential("pc-session-a")
            val provider = AurisTokenProvider(
                clientProvider = { AurisAuthClient(server.url("/").toString().trimEnd('/')) },
                credentialProvider = credential,
            )

            // Acquire once (what the trigger/drain pass does); the peek then serves
            // exactly that fresh token for the current identity -- no second exchange.
            assertEquals("access-1", provider.currentToken())
            assertEquals("access-1", provider.peekCurrentToken())
            assertEquals(1, exchangeCalls)

            // ACCOUNT SWITCH UNDER THE TOKEN: the synchronous read has no coroutine to
            // suspend, so its safety IS the identity check -- it must refuse, never serve
            // the previous account's token, and never dial a silent acquisition.
            credential.value = "pc-session-b"
            assertNull(provider.peekCurrentToken())
            assertEquals(1, exchangeCalls)

            // LOGOUT: same refusal, fail closed.
            credential.value = null
            assertNull(provider.peekCurrentToken())
            assertEquals(1, exchangeCalls)
        }
    }

    @Test
    fun `an account switch re-acquires instead of serving the previous account's token`() = runTest {
        val bodies = mutableListOf<String>()
        var exchangeCalls = 0
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    exchangeCalls += 1
                    bodies += request.body.readUtf8()
                    return MockResponse().setResponseCode(200)
                        .setBody(tokensResponse("access-$exchangeCalls", "r-$exchangeCalls"))
                }
            }
            server.start()

            val credential = FakeCredential("pc-session-a")
            val provider = AurisTokenProvider(
                clientProvider = { AurisAuthClient(server.url("/").toString().trimEnd('/')) },
                credentialProvider = credential,
            )

            assertEquals("access-1", provider.currentToken())

            // A different account is now signed in, with the first account's
            // token still well inside its lifetime.
            credential.value = "pc-session-b"
            assertEquals("access-2", provider.currentToken())
            assertTrue("second exchange carried the new credential", bodies[1].contains("pc-session-b"))
            assertTrue("the new account's token is then reused", provider.currentToken() == "access-2")
            assertEquals(2, exchangeCalls)
        }
    }

    @Test
    fun `a definitive 401 inside the skew window never serves the cached bearer`() = runTest {
        var phase = 0
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (phase == 0) {
                        // Stale under the 30s skew, still inside its lifetime:
                        // normally the token that may keep serving.
                        return MockResponse().setResponseCode(200).setBody(tokensResponse("access-valid", expiresIn = 10))
                    }
                    return MockResponse().setResponseCode(401).setBody("""{"code":"refresh_reused"}""")
                }
            }
            server.start()

            val provider = AurisTokenProvider(
                clientProvider = { AurisAuthClient(server.url("/").toString().trimEnd('/')) },
                credentialProvider = FakeCredential("pc-session"),
            )

            assertEquals("access-valid", provider.currentToken())

            // Upstream says this identity is finished (a replayed refresh token
            // revokes the chain). A still-valid bearer is exactly what must not
            // be served: it is the one we were just told is invalid.
            phase = 1
            assertNull(provider.currentToken())
        }
    }

    @Test
    fun `a 401 from refresh falls back to re-acquiring from the credential`() = runTest {
        var exchangeCalls = 0
        var refreshCalls = 0
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.contains("/auth/refresh") -> {
                            refreshCalls += 1
                            MockResponse().setResponseCode(401).setBody("""{"code":"refresh_reused"}""")
                        }

                        else -> {
                            exchangeCalls += 1
                            // First exchange yields a stale-but-refreshable pair,
                            // the second (post-401) yields a usable token.
                            val body = if (exchangeCalls == 1) {
                                tokensResponse("access-stale", "r-1", expiresIn = 0)
                            } else {
                                tokensResponse("access-exchanged", "r-2")
                            }
                            MockResponse().setResponseCode(200).setBody(body)
                        }
                    }
                }
            }
            server.start()

            val provider = AurisTokenProvider(
                clientProvider = { AurisAuthClient(server.url("/").toString().trimEnd('/')) },
                credentialProvider = FakeCredential("pc-session"),
            )

            // Freshly fetched but already-stale pair: the next call must refresh.
            provider.currentToken()
            val second = provider.currentToken()

            assertEquals("access-exchanged", second)
            assertEquals(1, refreshCalls)
            assertEquals(2, exchangeCalls)
        }
    }

    @Test
    fun `no credential fails closed with no request`() = runTest {
        MockWebServer().use { server ->
            server.start()

            val provider = AurisTokenProvider(
                clientProvider = { AurisAuthClient(server.url("/").toString().trimEnd('/')) },
                credentialProvider = FakeCredential(null),
            )

            assertNull(provider.currentToken())
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun `unconfigured auth fails closed without dialing`() = runTest {
        MockWebServer().use { server ->
            server.start()

            val provider = AurisTokenProvider(
                clientProvider = { null },
                credentialProvider = FakeCredential("pc-session"),
            )

            assertNull(provider.currentToken())
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun `an inconclusive failure keeps a still-valid token instead of failing the request`() = runTest {
        var phase = 0
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (phase > 0) {
                        // Both upstream paths unreachable: verification is
                        // inconclusive, not a rejection.
                        return MockResponse().setResponseCode(503).setHeader("Retry-After", "5")
                    }
                    // 10s lifetime: stale under the 30s skew (so the refresh
                    // path is attempted) yet still unexpired.
                    return MockResponse().setResponseCode(200).setBody(tokensResponse("access-valid", expiresIn = 10))
                }
            }
            server.start()

            val provider = AurisTokenProvider(
                clientProvider = { AurisAuthClient(server.url("/").toString().trimEnd('/')) },
                credentialProvider = FakeCredential("pc-session"),
            )

            assertEquals("access-valid", provider.currentToken())

            // Upstream verification path now fails inconclusively: the client
            // must not dial unauthenticated, must not sign the user out, and
            // must keep serving the token that is still within its lifetime.
            phase = 1
            assertEquals("access-valid", provider.currentToken())
        }
    }

    @Test
    fun `an inconclusive exchange failure fails closed and caches nothing`() = runTest {
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setResponseCode(503)
            }
            server.start()

            val provider = AurisTokenProvider(
                clientProvider = { AurisAuthClient(server.url("/").toString().trimEnd('/')) },
                credentialProvider = FakeCredential("pc-session"),
            )

            assertNull(provider.currentToken())
            assertNull(provider.currentToken())
            // Each attempt is one request; nothing is cached or retried in-turn.
            assertEquals(2, server.requestCount)
        }
    }
}
