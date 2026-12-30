package au.com.shiftyjelly.pocketcasts.voicecontrol.upload.account

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import retrofit2.Retrofit

/**
 * The 401 staleness fence, exercised through the real `VoiceSharingAccountOperations` on a
 * MockWebServer.
 *
 * A `401` may be answering a bearer that is no longer current: a refresh that landed while the
 * request was in flight, a signed-out session, a switched account. Committing effects on such a
 * rejection would punish the user for a response that says nothing about the session they hold
 * now — clearing their sharing consent or deleting local data because a *previous* token was
 * refused.
 *
 * The fence reads the session's token at the moment the rejection is handled — never a copy taken
 * when the request was issued — and compares it against the bearer the refused request carried.
 * A refusal that commits asks for a renewal: a DIFFERENT token means an ordinary expiry, and
 * nothing permanent may follow; the same token or none means the credential is genuinely dead.
 */
@RunWith(RobolectricTestRunner::class)
class AccountSessionStalenessFenceTest {

    private lateinit var server: MockWebServer
    private lateinit var state: VoiceSharingAccountState
    private lateinit var owner: UpstreamOwner

    private val ownerInvalidations: MutableList<Unit> = java.util.Collections.synchronizedList(mutableListOf())
    private val aurisRefusals: MutableList<Unit> = java.util.Collections.synchronizedList(mutableListOf())

    /**
     * An Auris provider whose token the test rotates; it records the fence's reads.
     * `rotateOnFenceRead` models a refresh landing while the request is in flight: the token the
     * request carried was minted before, the fence's read happens after.
     */
    private class FakeAurisToken(
        var token: String?,
        private val rotateOnFenceRead: Boolean = false,
        /** What a renewal leaves in the session: a fresh mint, or `null` for nothing. */
        var renewedToken: String? = null,
    ) : au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisScopedTokenProviding {
        val fenceReads = mutableListOf<String?>()

        override suspend fun currentToken(): String? = token

        override suspend fun currentTokenForFence(): String? {
            if (rotateOnFenceRead) token = "access-2"
            fenceReads += token
            return token
        }

        override suspend fun refreshToken() {
            token = renewedToken
        }
    }

    @Before
    fun setUp() {
        ownerInvalidations.clear()
        aurisRefusals.clear()
        server = MockWebServer()
        server.start()
        state = VoiceSharingAccountState()
        owner = UpstreamOwner()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun operations(auris: FakeAurisToken): VoiceSharingAccountOperations {
        val api = VoiceSharingAccountApi.create(Retrofit.Builder().baseUrl(server.url("/")), OkHttpClient())
        return VoiceSharingAccountOperations(
            api = api,
            state = state,
            currentAccountName = { owner.accountName },
            aurisToken = auris,
            onCredentialInvalid = { ownerInvalidations += Unit },
            onAurisCredentialRefused = {
                aurisRefusals += Unit
                auris.refreshToken()
            },
        )
    }

    private fun refused(): MockResponse = MockResponse().setResponseCode(401)

    @Test
    fun `a 401 answering a token that has since been refreshed commits nothing`() = runBlocking {
        // The request goes out carrying access-1; the session rotates before the 401 is handled.
        val auris = FakeAurisToken("access-1", rotateOnFenceRead = true)
        val ops = operations(auris)

        server.enqueue(refused())
        val applied = ops.refreshProjection()

        assertEquals("Bearer access-1", server.takeRequest().getHeader("Authorization"))
        assertEquals(false, applied)
        assertEquals(
            "the fence must have read the session at the rejection, not at the issue",
            1,
            auris.fenceReads.size,
        )
        assertEquals("a superseded token decides nothing: no re-mint", 0, aurisRefusals.size)
        assertEquals("a superseded token decides nothing: no wipe", 0, ownerInvalidations.size)
    }

    @Test
    fun `a committed refusal whose renewal replaces the token does not wipe the account`() = runBlocking {
        // The renewed token is what the fence sees at the second read, and it differs.
        val auris = FakeAurisToken("access-1", renewedToken = "access-renewed")
        val ops = operations(auris)

        server.enqueue(refused())
        ops.refreshProjection()

        assertEquals("Bearer access-1", server.takeRequest().getHeader("Authorization"))
        assertEquals("the committed refusal asked for a re-mint", 1, aurisRefusals.size)
        assertEquals("an ordinary expiry is not a revocation", 0, ownerInvalidations.size)
    }

    @Test
    fun `a committed refusal whose renewal returns nothing wipes the account once`() = runBlocking {
        // The renewal produces no different token: the credential is genuinely dead.
        val auris = FakeAurisToken("access-1", renewedToken = null)
        val ops = operations(auris)

        server.enqueue(refused())
        ops.refreshProjection()

        assertEquals("the credential is dead, so the account state goes", 1, ownerInvalidations.size)
    }

    @Test
    fun `a 401 answering a signed-out session commits nothing`() = runBlocking {
        val auris = FakeAurisToken("access-1")
        val ops = operations(auris)
        auris.token = null // signed out while the request was in flight

        server.enqueue(refused())
        ops.refreshProjection()

        assertEquals("a session the user no longer holds decides nothing", 0, ownerInvalidations.size)
        assertEquals(0, aurisRefusals.size)
    }
}
