package au.com.shiftyjelly.pocketcasts.voicecontrol.upload.account

import dagger.Lazy
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.enrollment.EnrollmentController
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.enrollment.EnrollmentDisclosure
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.enrollment.EnrollmentOutcome
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.InMemoryChoicePersistence
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SavedSharingChoice
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SharingChoicePersistence
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SavedSharingChoiceStore
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SharingChoiceState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Retrofit

/**
 * THE INTEGRATED TAP-ORDERING CONTROL (Reviewer on spec's out-of-order case, at `c2ce670cc7`).
 * `EnrollmentController.withdraw()` deliberately does NOT queue behind an in-flight enrollment —
 * the user's stop must never wait — so two PUTs CAN be in flight at once. The fence's supersession
 * must therefore reach the operations' apply: a superseded enrollment's answer must not publish the
 * projection or persist the durable choice AFTER the withdrawal landed.
 *
 * Sequence: enroll PUT parked at the server → withdrawal issued and fully applied (its answer
 * applied, durable choice WITHDRAWN) → the parked enroll answer is released. The enrollment was
 * superseded the moment the withdrawal was issued, so its answer must be discarded: the projection
 * and the durable record stay withdrawn and capture stays off.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IntegratedTapOrderingTest {

    private lateinit var server: MockWebServer
    private lateinit var owner: TestOwner
    private lateinit var state: VoiceSharingAccountState
    private lateinit var operations: VoiceSharingAccountOperations
    private lateinit var controller: EnrollmentController
    private lateinit var saved: SavedSharingChoiceStore
    private lateinit var savedPersistence: SharingChoicePersistence

    /** Every reply is a SPEC: an optional latch that parks it, then the response. FIFO order. */
    private class GatedDispatcher : Dispatcher() {
        private data class Spec(val response: MockResponse, val gate: CountDownLatch?)
        private val specs = LinkedBlockingQueue<Spec>()

        fun enqueue(response: MockResponse, gate: CountDownLatch? = null) {
            specs.add(Spec(response, gate))
        }

        override fun dispatch(request: RecordedRequest): MockResponse {
            val spec = specs.poll(10, TimeUnit.SECONDS) ?: return MockResponse().setResponseCode(500)
            spec.gate?.await(10, TimeUnit.SECONDS)
            return spec.response
        }
    }

    private val gated get() = server.dispatcher as GatedDispatcher

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = GatedDispatcher()
        server.start()
        owner = TestOwner()
        state = VoiceSharingAccountState()
        savedPersistence = InMemoryChoicePersistence()
        saved = SavedSharingChoiceStore(savedPersistence)
        operations = VoiceSharingAccountOperations(
            api = VoiceSharingAccountApi.create(Retrofit.Builder().baseUrl(server.url("/")), OkHttpClient()),
            state = state,
            currentAccountName = { owner.accountName },
            aurisToken = ownerToken(owner),
            onCredentialInvalid = { },
            onAurisCredentialRefused = { },
            savedSharingChoice = saved,
            currentSession = { owner.sessionGeneration() },
        )
        controller = EnrollmentController(
            enrollOperation = { version, mayApply -> operations.enroll(version, mayApply) },
            withdrawOperation = { mayApply, account, session -> operations.withdraw(mayApply, account, session) },
            deleteOperation = { false },
            clearLocalPending = { },
            ownerSession = { owner.sessionGeneration() },
        )
        owner.issueToken("token-a")
        // Seed the projection with a withdrawn state so the enroll tap is a real off→on.
        gated.enqueue(
            MockResponse().setResponseCode(200).setBody(
                projectionJson(withdrawal = "withdrawn", enrolled = false, epoch = "epoch-1"),
            ),
        )
        runBlocking { operations.refreshProjection() }
        // DRAIN AND ASSERT the seed GET (Reviewer on `561d3c5b6e`): it must not be mistaken for a
        // mutation PUT by any later takeRequest.
        val seed = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("GET", seed.method)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `a superseded enrollment's answer cannot republish consent after a withdrawal applied`() = runBlocking {
        // The enroll PUT is PARKED AT A LATCH: the withdrawal will be issued and complete while it
        // is in flight. No sleeps — the withdrawal cannot start until the enroll PUT has arrived,
        // and its answer cannot apply until the test releases the gate.
        val enrollGate = CountDownLatch(1)
        gated.enqueue(
            MockResponse().setResponseCode(200)
                .setBody(projectionJson(withdrawal = "active", enrolled = true, epoch = "epoch-tap", disclosure = "v3")),
            gate = enrollGate,
        )
        val enroll = async(Dispatchers.IO) { controller.enroll(EnrollmentDisclosure.VERSION) }
        val enrollPut = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("PUT", enrollPut.method) // the enroll PUT reached the server and is parked

        // The withdrawal runs and applies NOW, while the enroll answer is still parked.
        gated.enqueue(
            MockResponse().setResponseCode(200).setBody(
                projectionJson(withdrawal = "withdrawn", enrolled = false, epoch = "epoch-tap"),
            ),
        )
        val outcome = controller.withdraw()
        assertTrue("PREMISE: the withdrawal applied", outcome is EnrollmentOutcome.Applied)
        val account = owner.accountName!!
        assertEquals(
            "PREMISE: the durable choice is withdrawn",
            SharingChoiceState.WITHDRAWN,
            saved.read(account)?.state,
        )
        assertEquals(
            "PREMISE: the projection is withdrawn",
            WithdrawalState.WITHDRAWN,
            state.projection.value!!.withdrawalState,
        )

        enrollGate.countDown() // the superseded enrollment's answer is released
        enroll.await()

        assertEquals(
            "a superseded enrollment's answer must not republish enrollment in the projection",
            WithdrawalState.WITHDRAWN,
            state.projection.value!!.withdrawalState,
        )
        assertFalse(
            "and it must not re-enable the durable choice",
            saved.read(account)?.state == SharingChoiceState.ENROLLED,
        )
    }

    /**
     * THE MIRROR (spec's bot finding on `561d3c5b6e`): off then ON, with the late WITHDRAW answer
     * landing after the newer enroll applied. A superseded withdrawal's answer must not republish
     * WITHDRAWN — neither in the projection nor over the newer ENROLLED durable record.
     */
    /**
     * THE TAP-TIME ADMISSION vs AN IN-FLIGHT ENROLLMENT: the Off tap's admission step supersedes
     * the parked enrollment attempt and writes the durable WITHDRAWN record. When the enrollment's
     * answer is finally released, the fence refuses its effects — the stop stands.
     */
    /**
     * BOUND-ACCOUNT RACE AT ISSUE: the identity snapshot taken inside issue is
     * validated against the admitted account AND session, before credential acquisition and again
     * after it. Staged with a scripted identity: A at admission and at the entry check, B at the
     * issue snapshot — a switch in the gap must produce ZERO PUTs.
     */
    @Test
    fun `a withdrawal admitted for A sends nothing when the account switches to B before the request`() = runBlocking {
        val savedStore = SavedSharingChoiceStore(InMemoryChoicePersistence())
        // Identity reads in order: admission (liveAccount, separate), the setVoiceSharing entry check (A),
        // then the issue snapshot (B) — the switch lands in the check-to-snapshot gap, which the
        // snapshot validation is what closes.
        val identity = java.util.concurrent.ConcurrentLinkedQueue(listOf("a@example.com", "b@example.com"))
        val ops = VoiceSharingAccountOperations(
            api = VoiceSharingAccountApi.create(Retrofit.Builder().baseUrl(server.url("/")), OkHttpClient()),
            state = state,
            currentAccountName = { identity.poll() ?: "b@example.com" },
            aurisToken = ownerToken(owner),
            onCredentialInvalid = { },
            onAurisCredentialRefused = { },
            savedSharingChoice = savedStore,
            currentSession = { owner.sessionGeneration() },
        )
        val session = owner.sessionGeneration()
        val boundController = EnrollmentController(
            enrollOperation = { version, mayApply -> ops.enroll(version, mayApply) },
            withdrawOperation = { mayApply, admittedAccount, admittedSession -> ops.withdraw(mayApply, admittedAccount, admittedSession) },
            deleteOperation = { false },
            clearLocalPending = { },
            ownerSession = { session },
            recordLocalWithdrawal = { tapped -> if (tapped == "a@example.com") savedStore.recordWithdrawn(tapped) else false },
            liveAccount = { "a@example.com" },
        )
        val admission = boundController.admitWithdrawal()
        assertTrue("PREMISE: the tap admitted for A", admission != null)

        val outcome = boundController.withdraw(admission)
        assertTrue("the stale admission must be refused", outcome is EnrollmentOutcome.Superseded || outcome is EnrollmentOutcome.Failed)
        // setUp's seed GET was already consumed by the fixture (requestCount == 1). Anything MORE
        // on the wire would be the withdrawal PUT going out for B.
        assertEquals(
            "a withdrawal admitted for A must not PUT anything for B (only the consumed seed GET exists)",
            1,
            server.requestCount,
        )
    }

    /**
     * PRE-TAP ANSWER STAGED AT THE LATCH: the GET is observed IN FLIGHT, then the
     * tap-time write lands, then the answer is released — it must not republish ENROLLED.
     */
    @Test
    fun `a refresh answer held at the latch cannot republish enrollment over the tap-time stop`() = runBlocking {
        val account = owner.accountName!!
        assertTrue("PREMISE: enrolled durably", saved.recordEnrolled(account, "epoch-1", "v3"))
        val getLatch = CountDownLatch(1)
        gated.enqueue(
            MockResponse().setResponseCode(200)
                .setBody(projectionJson(withdrawal = "active", enrolled = true, epoch = "epoch-1", disclosure = "v3")),
            gate = getLatch,
        )
        val refresh = async(Dispatchers.IO) { operations.refreshProjection() }
        assertEquals("GET", server.takeRequest(5, TimeUnit.SECONDS)!!.method) // the GET is in flight

        // THE TAP: the admission's durable WITHDRAWN write while the answer is held.
        assertTrue(saved.recordWithdrawn(account))

        getLatch.countDown()
        refresh.await()
        assertEquals(
            "the durable record still refuses",
            SharingChoiceState.WITHDRAWN,
            saved.read(account)?.state,
        )
        assertFalse(
            "admission refuses",
            saved.enrolledChoiceFor(account) != null,
        )
    }

    /**
     * THE INTERLEAVING THE LOCK EXISTS FOR: a refresh apply that has ALREADY read the old
     * ENROLLED choice (it passed the WITHDRAWN check) while the tap's durable WITHDRAWN write
     * commits. The production tap-time writer and the refresh apply take the SAME publication
     * lock, so the two critical sections cannot interleave: either the refresh persists first and
     * the tap's WITHDRAWN lands after it, or the tap lands first and the refresh's own WITHDRAWN
     * check discards it. Either way the durable record ends WITHDRAWN. Removing the lock lets the
     * paused refresh persist ENROLLED over the tap's WITHDRAWN.
     */
    @Test
    fun `a refresh paused after reading the old choice cannot interleave with the tap's commit`() = runBlocking {
        val account = owner.accountName!!
        assertTrue("PREMISE: enrolled durably", saved.recordEnrolled(account, "epoch-1", "v3"))

        // Gate INSIDE the refresh apply: the wrapper store pauses the refresh at its durable-choice
        // read, i.e. after it has read ENROLLED and decided to persist it.
        val refreshReadReached = CountDownLatch(1)
        val releaseRefreshRead = CountDownLatch(1)
        val tapWriteArrived = CountDownLatch(1)
        val realPersistence = savedPersistence
        // The wrapper lets the refresh READ the real ENROLLED value first, THEN blocks it: the
        // refresh is paused holding ENROLLED, past its WITHDRAWN check, ready to persist. The
        // write hook signals when the tap's WITHDRAWN write lands, so the test can observe the
        // lock blocking it during the pause.
        val gatedPersistence = object : SharingChoicePersistence {
            var readArmed = true
            override fun read(account: String): SavedSharingChoice? {
                val value = realPersistence.read(account)
                if (readArmed && account == owner.accountName) {
                    readArmed = false
                    refreshReadReached.countDown()
                    releaseRefreshRead.await(10, TimeUnit.SECONDS)
                }
                return value
            }
            override fun write(choice: SavedSharingChoice): Boolean {
                val written = realPersistence.write(choice)
                if (choice.state == SharingChoiceState.WITHDRAWN) {
                    tapWriteArrived.countDown()
                }
                return written
            }
        }
        val gatedStore = SavedSharingChoiceStore(gatedPersistence)
        // ONE production composition: the refresh operations and the tap-time writer must share the
        // SAME publication lock (the startup's state), or the staging proves nothing.
        val startup = VoiceSharingAccountStartup(
            syncAccountManager = org.mockito.kotlin.mock {
                org.mockito.kotlin.whenever(it.getEmail()).thenReturn(owner.accountName)
            },
            context = org.mockito.kotlin.mock(),
            retrofit = Lazy { Retrofit.Builder().baseUrl(server.url("/")).client(OkHttpClient()).build() },
            aurisToken = ownerToken(owner),
            savedSharingChoice = gatedStore,
        )
        val gatedOperations = startup.operations
        gated.enqueue(
            MockResponse().setResponseCode(200)
                .setBody(projectionJson(withdrawal = "active", enrolled = true, epoch = "epoch-1", disclosure = "v3")),
        )
        var refresh: kotlinx.coroutines.Job? = null
        var tap: kotlinx.coroutines.Job? = null
        try {
            refresh = launch(Dispatchers.IO) { gatedOperations.refreshProjection() }
            withTimeout(10_000) { refreshReadReached.await() }
            assertEquals("PREMISE: the refresh read the old ENROLLED choice", SharingChoiceState.ENROLLED, saved.read(account)?.state)

            // THE TAP: the production tap-time writer, while the refresh is paused after its read.
            val writer = startup.localWithdrawalWriter()
            tap = launch(Dispatchers.IO) { writer(account) }
            // With the lock, the tap CANNOT write while the refresh is paused inside its scope:
            // bounded wait for the write signal, and it must not arrive. Without the lock the
            // write lands during the pause, the refresh then persists its stale ENROLLED, and the
            // final assertion goes red.
            assertFalse(
                "the publication lock must block the tap's write while the refresh holds the scope",
                tapWriteArrived.await(1, TimeUnit.SECONDS),
            )
            releaseRefreshRead.countDown()
            withTimeout(10_000) { tap.join() }
            refresh.join()
            assertTrue(
                "the tap's write must land once the refresh's scope is over",
                tapWriteArrived.await(5, TimeUnit.SECONDS),
            )

            assertEquals(
                "the tap's durable stop outlasts the paused refresh",
                SharingChoiceState.WITHDRAWN,
                saved.read(account)?.state,
            )
            assertFalse("admission refuses", saved.enrolledChoiceFor(account) != null)
        } finally {
            releaseRefreshRead.countDown()
            refresh?.cancel()
            tap?.cancel()
        }
    }

    @Test
    fun `the tap-time admission supersedes a parked enrollment answer before it can apply`() = runBlocking {
        val account = owner.accountName!!
        val tapController = EnrollmentController(
            enrollOperation = { version, mayApply -> operations.enroll(version, mayApply) },
            withdrawOperation = { mayApply, admitted, session -> operations.withdraw(mayApply, admitted, session) },
            deleteOperation = { false },
            clearLocalPending = { },
            ownerSession = { owner.sessionGeneration() },
            recordLocalWithdrawal = { tapped ->
                if (tapped == account) saved.recordWithdrawn(account) else false
            },
            liveAccount = { owner.accountName },
        )
        assertTrue("PREMISE: enrolled durably", saved.recordEnrolled(account, "epoch-1", "v3"))

        // The enroll PUT is parked at a latch; the admission happens while it is in flight.
        val enrollLatch = CountDownLatch(1)
        gated.enqueue(
            MockResponse().setResponseCode(200)
                .setBody(projectionJson(withdrawal = "active", enrolled = true, epoch = "epoch-tap", disclosure = "v3")),
            gate = enrollLatch,
        )
        val enroll = async(Dispatchers.IO) { tapController.enroll(EnrollmentDisclosure.VERSION) }
        assertEquals("PUT", server.takeRequest(5, TimeUnit.SECONDS)!!.method)

        // THE TAP: synchronous admission — supersede + durable WITHDRAWN write.
        val admission = tapController.admitWithdrawal()
        assertTrue("PREMISE: the tap admitted", admission != null)
        assertEquals(
            "the tap-time write closed admission",
            SharingChoiceState.WITHDRAWN,
            saved.read(account)?.state,
        )

        // The parked enrollment answer is released: the fence must refuse its effects.
        enrollLatch.countDown()
        enroll.await()
        assertFalse(
            "the superseded enrollment must not re-enable the durable choice",
            saved.enrolledChoiceFor(account) != null,
        )
        assertEquals(
            "the durable record still refuses",
            SharingChoiceState.WITHDRAWN,
            saved.read(account)?.state,
        )
    }

    @Test
    fun `a superseded withdrawal's answer cannot republish withdrawn over a newer enrollment`() = runBlocking {
        // Seed ENROLLED so the withdraw tap is a real on→off.
        gated.enqueue(
            MockResponse().setResponseCode(200).setBody(
                projectionJson(withdrawal = "active", enrolled = true, epoch = "epoch-1", disclosure = "v3"),
            ),
        )
        runBlocking { operations.refreshProjection() }
        val seed = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("GET", seed.method) // drained: the second PUT cannot be confused with the seed

        // The withdraw PUT is PARKED AT A LATCH; the enroll will be issued and complete while it is
        // in flight. The gate — not a sleep — holds the withdraw answer in flight.
        val withdrawGate = CountDownLatch(1)
        gated.enqueue(
            MockResponse().setResponseCode(200)
                .setBody(projectionJson(withdrawal = "withdrawn", enrolled = false, epoch = "epoch-off")),
            gate = withdrawGate,
        )
        val withdraw = async(Dispatchers.IO) { controller.withdraw() }
        val withdrawPut = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("PUT", withdrawPut.method) // the withdraw PUT reached the server and is parked

        // The enroll runs and applies NOW, while the withdraw answer is still parked.
        gated.enqueue(
            MockResponse().setResponseCode(200).setBody(
                projectionJson(withdrawal = "active", enrolled = true, epoch = "epoch-on", disclosure = "v3"),
            ),
        )
        val outcome = controller.enroll(EnrollmentDisclosure.VERSION)
        assertTrue("PREMISE: the enrollment applied", outcome is EnrollmentOutcome.Applied)
        val account = owner.accountName!!
        assertEquals(
            "PREMISE: the durable choice is enrolled",
            SharingChoiceState.ENROLLED,
            saved.read(account)?.state,
        )
        assertEquals("epoch-on", saved.read(account)?.epoch)

        withdrawGate.countDown() // the superseded withdrawal's answer is released
        withdraw.await()

        assertEquals(
            "a superseded withdrawal's answer must not republish withdrawn in the projection",
            WithdrawalState.ACTIVE,
            state.projection.value!!.withdrawalState,
        )
        assertEquals(
            "and it must not overwrite the newer ENROLLED durable record",
            SharingChoiceState.ENROLLED,
            saved.read(account)?.state,
        )
        assertEquals("epoch-on", saved.read(account)?.epoch)
    }

    private fun projectionJson(
        withdrawal: String,
        enrolled: Boolean,
        epoch: String?,
        disclosure: String? = null,
    ): String = buildString {
        append("{\"schema_version\":1,")
        append("\"plan\":\"free\",")
        append("\"voice_sharing_enrolled\":$enrolled,")
        append("\"enrollment_epoch\":${epoch?.let { "\"$it\"" } ?: "null"},")
        append("\"accepted_disclosure_version\":${disclosure?.let { "\"$it\"" } ?: "null"},")
        append("\"withdrawal_state\":\"$withdrawal\"}")
    }
}
