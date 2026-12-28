package au.com.shiftyjelly.pocketcasts.voicecontrol.upload.account

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit

/**
 * What a `401` is allowed to do to the user's standing.
 *
 * `handleUnauthorized` fires two effects: ask for a new credential, and clear local credential
 * state. Both are irreversible for the user (the second deletes what the device holds), so a `401`
 * for a bearer that is no longer current — because the session was refreshed while the request was
 * in flight — must commit NOTHING. That is the case this file exists for, and it is the one that is
 * easy to get wrong in the direction of "cleared a little extra".
 *
 * The real HTTP boundary is used here, so what is asserted is the decision made after a genuine
 * rejection, not a mock's opinion of it.
 */
class VoiceSharingUnauthorizedCommitTest {

    private lateinit var server: MockWebServer
    private lateinit var operations: VoiceSharingAccountOperations
    private lateinit var owner: TestOwner
    private val credentialInvalidations = AtomicInteger(0)
    private val refreshRequests = AtomicInteger(0)

    /** The session's token as of now: mutable, so a test can rotate it under a request. */
    private class RotatingToken(var value: String?) : au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisScopedTokenProviding {
        override suspend fun currentToken(): String? = value

        override suspend fun currentTokenForFence(): String? = value

        override suspend fun refreshToken() = Unit
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val api = VoiceSharingAccountApi.create(Retrofit.Builder().baseUrl(server.url("/")), OkHttpClient())
        owner = TestOwner()
        owner.issueToken("current-token")
        operations = VoiceSharingAccountOperations(
            api = api,
            state = VoiceSharingAccountState(),
            currentAccountName = { owner.accountName },
            aurisToken = ownerToken(owner),
            onCredentialInvalid = { credentialInvalidations.incrementAndGet() },
            onAurisCredentialRefused = { refreshRequests.incrementAndGet() },
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun projection() = MockResponse().setResponseCode(200).setBody(
        """{"schema_version":1,"plan":"free","voice_sharing_enrolled":false,"enrollment_epoch":null,""" +
            """"accepted_disclosure_version":null,"withdrawal_state":"not_enrolled"}""",
    )

    @Test
    fun `a 401 on the current token commits and asks for one refresh`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        val applied = operations.refreshProjection()

        assertEquals("the refresh is a failure, not an application", false, applied)
        assertEquals("no silent retry after the rejection", 1, server.requestCount)
        // The renewal here answers nothing (the token stays), which is an outage, not a refusal:
        // the user still holds the session, so nothing permanent may follow.
        assertEquals("an unanswered renewal is not a dead credential", 0, credentialInvalidations.get())
        assertEquals("and the caller is asked to renew it", 1, refreshRequests.get())
    }

    @Test
    fun `an outage during renewal does not invalidate the credential`() = runBlocking {
        // The renewal endpoint answers nothing: offline, timeout, 5xx, 429. The tokens stay, so
        // the user still holds a working session; only a refusal that CLEARS the tokens may
        // count as a dead credential.
        server.enqueue(MockResponse().setResponseCode(401))
        operations.refreshProjection()

        assertEquals("the outage keeps the credential", 0, credentialInvalidations.get())
    }

    @Test
    fun `a refusal that clears the session invalidates the credential once`() = runBlocking {
        // The renewal is answered with a refusal: the refresh function drops the tokens, exactly
        // what the real refresher does on a refused refresh token. THAT is a dead credential.
        val token = object : au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisScopedTokenProviding {
            var value: String? = "current-token"
            override suspend fun currentToken(): String? = value
            override suspend fun currentTokenForFence(): String? = value
            override suspend fun refreshToken() {
                value = null // the refresher cleared the session's credentials
            }
        }
        val operations = VoiceSharingAccountOperations(
            api = VoiceSharingAccountApi.create(Retrofit.Builder().baseUrl(server.url("/")), OkHttpClient()),
            state = VoiceSharingAccountState(),
            currentAccountName = { owner.accountName },
            aurisToken = token,
            onCredentialInvalid = { credentialInvalidations.incrementAndGet() },
            // Production wiring: the refusal goes through the provider, which drops the tokens.
            onAurisCredentialRefused = {
                refreshRequests.incrementAndGet()
                token.refreshToken()
            },
        )
        server.enqueue(MockResponse().setResponseCode(401))
        operations.refreshProjection()

        assertEquals("a cleared session is a dead credential", 1, credentialInvalidations.get())
    }

    @Test
    fun `a 401 for a token refreshed while the request was in flight commits nothing`() = runBlocking {
        // The scenario: a request goes out carrying token A, the session renews to B before the
        // server's 401 comes back, and the 401 is therefore about a credential the user no longer
        // holds. The refresh function models that by rotating on the first call, which is exactly
        // what the real one does -- the fence then compares against B and must commit nothing.
        val token = object : au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisScopedTokenProviding {
            var value: String? = "token-a"
            override suspend fun currentToken(): String? = value
            override suspend fun currentTokenForFence(): String? = value
            override suspend fun refreshToken() = Unit
        }
        val operations = VoiceSharingAccountOperations(
            api = VoiceSharingAccountApi.create(Retrofit.Builder().baseUrl(server.url("/")), OkHttpClient()),
            state = VoiceSharingAccountState(),
            currentAccountName = { owner.accountName },
            aurisToken = token,
            onCredentialInvalid = { credentialInvalidations.incrementAndGet() },
            onAurisCredentialRefused = { refreshRequests.incrementAndGet() },
        )

        // Rotate from INSIDE the server's response delivery: the request has been issued with
        // token-a when the rotation happens, so the 401 that follows answers a superseded bearer.
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                token.value = "token-b"
                return MockResponse().setResponseCode(401)
            }
        }
        operations.refreshProjection()

        assertEquals(
            "a 401 answering a superseded token must not clear local credential state",
            0,
            credentialInvalidations.get(),
        )
        assertEquals("nor ask for another refresh", 0, refreshRequests.get())
    }

    @Test
    fun `a 401 whose renewal is refused clears the credential`() = runBlocking {
        // The 401 branch where the renewal cannot replace the token: the rejection is answered,
        // and because the credential is now known dead, local state is cleared exactly once so the
        // user is asked to sign in rather than left in a session that cannot work.
        var renewals = 0
        var cleared = 0
        val token = object : au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisScopedTokenProviding {
            @Volatile var value: String? = "token-a"
            override suspend fun currentToken(): String? = value
            override suspend fun currentTokenForFence(): String? = value

            // The production wiring is `onAurisCredentialRefused = { aurisToken.refreshToken() }`,
            // so the renewal lands here rather than in a callback the test could count. A refusal
            // is answered: the refresher clears the session's credentials.
            override suspend fun refreshToken() {
                renewals++
                value = null
            }
        }
        val operations = VoiceSharingAccountOperations(
            api = VoiceSharingAccountApi.create(Retrofit.Builder().baseUrl(server.url("/")), OkHttpClient()),
            state = VoiceSharingAccountState(),
            currentAccountName = { "user@example.com" },
            aurisToken = token,
            onCredentialInvalid = { cleared++ },
        )

        server.enqueue(MockResponse().setResponseCode(401))
        val applied = operations.refreshProjection()

        assertEquals("a rejected request is not an applied refresh", false, applied)
        assertEquals("the session renews itself once", 1, renewals)
        // The renewal did not produce a new token, which means the session could not renew at all.
        // That is NOT "the refresh succeeded": nothing was replaced, the stored credential is dead,
        // and leaving the account looking healthy would strand the user in a signed-in state where
        // every request 401s and nothing ever asks them to sign in again.
        assertEquals("a credential that could not be renewed is cleared", 1, cleared)
    }

    @Test
    fun `one 401 clears the credential exactly once`() = runBlocking {
        // Bounded by the request, not by wall-clock: a single rejection must produce a single
        // consequence. Two attempts at the same request would otherwise mean two prompts.
        var renewals = 0
        var cleared = 0
        val token = object : au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisScopedTokenProviding {
            var value: String? = "token-a"
            override suspend fun currentToken(): String? = value
            override suspend fun currentTokenForFence(): String? = value

            // The renewal is REFUSED, and the refresher drops the credentials.
            override suspend fun refreshToken() {
                renewals++
                value = null
            }
        }
        val operations = VoiceSharingAccountOperations(
            api = VoiceSharingAccountApi.create(Retrofit.Builder().baseUrl(server.url("/")), OkHttpClient()),
            state = VoiceSharingAccountState(),
            currentAccountName = { "user@example.com" },
            aurisToken = token,
            onCredentialInvalid = { cleared++ },
        )

        server.enqueue(MockResponse().setResponseCode(401))
        operations.refreshProjection()

        assertEquals("the request is not retried after a rejection", 1, server.requestCount)
        assertEquals("one renewal attempt", 1, renewals)
        assertEquals("one clear", 1, cleared)
    }
}
