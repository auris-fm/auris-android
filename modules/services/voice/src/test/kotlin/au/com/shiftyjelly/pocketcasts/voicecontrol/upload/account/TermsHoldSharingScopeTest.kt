package au.com.shiftyjelly.pocketcasts.voicecontrol.upload.account

import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.InMemoryChoicePersistence
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SavedSharingChoiceStore
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The terms hold's scope on the sharing routes (docs/specs/accounts.md#accounts): while the
 * account still owes an acceptance, turning sharing ON is held — its bearer source is the
 * hold-aware one and fails closed — but turning sharing OFF is an account route the server does
 * not gate, so its withdrawal PUT still goes out, presented with the session's own token.
 */
class TermsHoldSharingScopeTest {

    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val bodies = CopyOnWriteArrayList<String>()
    private val queue = java.util.concurrent.ConcurrentLinkedQueue<MockResponse>()
    private lateinit var server: MockWebServer
    private lateinit var owner: TestOwner
    private lateinit var store: SavedSharingChoiceStore
    private lateinit var operations: VoiceSharingAccountOperations
    private val account = "user@example.com"

    /** The hold-aware bearer: null while held, the session token otherwise — the real provider's rule. */
    private class HeldAwareToken(private val owner: TestOwner, val held: java.util.concurrent.atomic.AtomicBoolean) : au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisScopedTokenProviding {
        override suspend fun currentToken(): String? = if (held.get()) null else owner.token?.value
        override suspend fun currentTokenForFence(): String? = owner.token?.value
        override suspend fun refreshToken() = Unit
    }

    private val held = java.util.concurrent.atomic.AtomicBoolean(true)
    private lateinit var heldToken: HeldAwareToken

    private fun withdrawalProjection() = MockResponse().setResponseCode(200).setBody(
        "{\"schema_version\":1,\"plan\":\"free\",\"voice_sharing_enrolled\":false," +
            "\"enrollment_epoch\":null,\"accepted_disclosure_version\":null," +
            "\"withdrawal_state\":\"withdrawn\"}",
    )

    @Before
    fun setUp() {
        owner = TestOwner()
        owner.issueToken("fixture-bearer")
        heldToken = HeldAwareToken(owner, held)
        store = SavedSharingChoiceStore(InMemoryChoicePersistence())
        server = MockWebServer()
        server.start()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.add(request)
                bodies.add(request.body.readUtf8())
                return queue.poll() ?: MockResponse().setResponseCode(500)
            }
        }
        operations = VoiceSharingAccountOperations(
            api = VoiceSharingAccountApi.create(
                retrofit2.Retrofit.Builder().baseUrl(server.url("/")),
                okhttp3.OkHttpClient(),
            ),
            state = VoiceSharingAccountState(),
            currentAccountName = { owner.accountName },
            aurisToken = heldToken,
            directBearer = { owner.token?.value },
            onCredentialInvalid = { },
            onAurisCredentialRefused = { },
            savedSharingChoice = store,
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `turning sharing OFF still works while the hold stands`() = runTest {
        assertTrue("PREMISE: enrolled", store.recordEnrolled(account, "epoch-1", "v1"))
        store.recordWithdrawn(account)
        store.recordPendingOff(account)
        queue.add(withdrawalProjection())

        val result = operations.withdraw()

        assertTrue("the withdrawal must apply while held", result is VoiceSharingMutationResult.OffApplied)
        val put = requests.single()
        assertEquals("PUT", put.method)
        assertEquals(
            "the withdraw must present the SESSION token directly, not the hold-aware source",
            "Bearer fixture-bearer",
            put.getHeader("Authorization"),
        )
    }

    @Test
    fun `turning sharing ON stays held`() = runTest {
        queue.add(MockResponse().setResponseCode(500))

        val result = operations.enroll("v1")

        assertTrue("the held enroll fails closed", result is VoiceSharingMutationResult.Failure)
        assertEquals("no request may leave while the hold stands", 0, requests.size)
    }
}
