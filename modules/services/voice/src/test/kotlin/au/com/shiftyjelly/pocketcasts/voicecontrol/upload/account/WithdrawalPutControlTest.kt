package au.com.shiftyjelly.pocketcasts.voicecontrol.upload.account

import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.enrollment.EnrollmentDisclosure
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Turning sharing OFF is ONE desired-state `PUT /api/v1/account/voice-sharing` with
 * `{"enrolled": false}` (Voice Sharing, Account operations). The withdrawal path — the tap, the
 * resend after a network failure, and the sign-out send — uses that PUT and nothing else: the old
 * `DELETE /api/v1/account/voice-sharing/data` route is gone from the server, so no request may
 * ever hit it. A `2xx` answer applies the durable withdrawn record and clears the pending-off
 * marker; anything else leaves the marker standing so the off is resent.
 */
@RunWith(RobolectricTestRunner::class)
class WithdrawalPutControlTest {

    private val account = "user@example.com"

    private lateinit var server: MockWebServer
    private lateinit var operations: VoiceSharingAccountOperations
    private lateinit var owner: TestOwner
    private lateinit var store: au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SavedSharingChoiceStore

    private val requests = ConcurrentLinkedQueue<RecordedRequest>()
    private val bodies = ConcurrentLinkedQueue<String>()
    private val queue = ConcurrentLinkedQueue<MockResponse>()

    private fun withdrawalProjection() = MockResponse().setResponseCode(200).setBody(
        "{\"schema_version\":1,\"plan\":\"free\",\"voice_sharing_enrolled\":false," +
            "\"enrollment_epoch\":null,\"accepted_disclosure_version\":null," +
            "\"withdrawal_state\":\"withdrawn\"}",
    )

    @Before
    fun setUp() {
        requests.clear()
        bodies.clear()
        queue.clear()
        server = MockWebServer()
        server.start()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.add(request)
                bodies.add(request.body.readUtf8())
                return queue.poll() ?: MockResponse().setResponseCode(500)
            }
        }
        owner = TestOwner()
        owner.issueToken("fixture-bearer")
        store = au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SavedSharingChoiceStore(
            au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.InMemoryChoicePersistence(),
        )
        operations = VoiceSharingAccountOperations(
            api = VoiceSharingAccountApi.create(
                retrofit2.Retrofit.Builder().baseUrl(server.url("/")),
                okhttp3.OkHttpClient(),
            ),
            state = VoiceSharingAccountState(),
            currentAccountName = { owner.accountName },
            aurisToken = ownerToken(owner),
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
    fun `withdrawal is the PUT enrolled false - never the deletion route`() = runTest {
        assertTrue("PREMISE: enrolled", store.recordEnrolled(account, "epoch-1", EnrollmentDisclosure.VERSION))
        store.recordWithdrawn(account)
        store.recordPendingOff(account)
        assertTrue("PREMISE: the off is pending", store.hasPendingOff(account))

        queue.add(withdrawalProjection())

        val result = operations.withdraw()

        assertTrue("the withdrawal must apply", result is VoiceSharingMutationResult.OffApplied)
        val put = requests.single()
        assertEquals("PUT", put.method)
        assertEquals("/api/v1/account/voice-sharing", put.path)
        assertTrue("the desired state is false: ${bodies.single()}", bodies.single().contains("\"enrolled\":false"))
        assertFalse("the confirmed 2xx cleared the pending-off flag", store.hasPendingOff(account))
    }

    @Test
    fun `resend uses the same PUT`() = runTest {
        assertTrue("PREMISE: enrolled", store.recordEnrolled(account, "epoch-1", EnrollmentDisclosure.VERSION))
        store.recordWithdrawn(account)
        store.recordPendingOff(account)

        queue.add(withdrawalProjection())

        val result = operations.resendOff(account)

        assertTrue(result is VoiceSharingMutationResult.OffApplied)
        assertEquals("PUT", requests.single().method)
        assertFalse(store.hasPendingOff(account))
    }
}
