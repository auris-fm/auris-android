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
        assertEquals("a rejection of the current token is a credential event", 1, credentialInvalidations.get())
        assertEquals("and the caller is asked to renew it", 1, refreshRequests.get())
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
}
