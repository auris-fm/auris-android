package au.com.shiftyjelly.pocketcasts.voicecontrol.upload.account

import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.enrollment.EnrollmentController
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.enrollment.EnrollmentDisclosure
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.enrollment.EnrollmentOutcome
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.InMemoryChoicePersistence
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SavedSharingChoiceStore
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SharingChoiceState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response

/**
 * THE OFF-TAP LOCAL RECORD CONTROLS (reviewer-required).
 *
 * The saved WITHDRAWN record is now THE local stop. These three controls pin the properties the
 * deleted LocalWithdrawalIntentStore used to provide, now resting on the durable choice record:
 *
 *  a. An off tap writes WITHDRAWN immediately, BEFORE the server answer resolves.
 *  b. That record STANDS when the withdrawal request FAILS and when offline.
 *  c. A stale ENROLLED refresh cannot release it: enrolledChoiceFor stays null.
 */
class OffTapLocalRecordControlTest {

    private val account = "user@example.com"

    private fun store() = SavedSharingChoiceStore(InMemoryChoicePersistence())

    private fun controller(
        store: SavedSharingChoiceStore,
        withdrawAnswer: CompletableDeferred<VoiceSharingMutationResult>,
        withdrawInvoked: CompletableDeferred<Unit>,
    ): EnrollmentController = EnrollmentController(
        enrollOperation = { _, _ -> VoiceSharingMutationResult.Failure },
        withdrawOperation = { _, _, _ ->
            withdrawInvoked.complete(Unit)
            withdrawAnswer.await()
        },
        deleteOperation = { false },
        clearLocalPending = {},
        // The writer honours the account it is handed (production semantics: the legacy path
        // passes the CURRENT account; a bound admission passes the tapped account; null writes
        // nothing).
        recordLocalWithdrawal = { tapped -> if (tapped == account) store.recordWithdrawn(tapped) else false },
        ownerSession = { 1L },
        liveAccount = { account },
    )

    /**
     * LEGACY CALL PATH: a plain `withdraw()` with no admission must still write the local stop
     * for the CURRENT account before the request is awaited — the production null handling.
     */
    @Test
    fun `a legacy withdrawal still writes the local stop for the current account before its answer`() = runBlocking {
        val store = store()
        assertTrue("PREMISE: enrolled with provenance", store.recordEnrolled(account, "epoch-1", EnrollmentDisclosure.VERSION))
        val withdrawInvoked = CompletableDeferred<Unit>()
        val withdrawAnswer = CompletableDeferred<VoiceSharingMutationResult>()
        val controller = controller(store, withdrawAnswer, withdrawInvoked)

        val w = async { controller.withdraw() }
        withdrawInvoked.await()
        assertEquals(
            "the legacy local stop landed for the current account while the answer is held",
            SharingChoiceState.WITHDRAWN,
            store.read(account)?.state,
        )
        assertFalse(
            "collection already refuses",
            store.enrolledChoiceFor(account) != null,
        )
        withdrawAnswer.complete(
            VoiceSharingMutationResult.Applied(
                au.com.shiftyjelly.pocketcasts.voicecontrol.upload.account.VoiceSharingAccountProjection(
                    plan = au.com.shiftyjelly.pocketcasts.voicecontrol.upload.account.VoiceSharingPlan.FREE,
                    voiceSharingEnrolled = false,
                    enrollmentEpoch = "epoch-1",
                    acceptedDisclosureVersion = null,
                    withdrawalState = WithdrawalState.WITHDRAWN,
                ),
            ),
        )
        w.join()
    }

    @Test
    fun `an off tap writes the WITHDRAWN record before the server answer resolves`() = runBlocking {
        val store = store()
        assertTrue("PREMISE: enrolled with provenance", store.recordEnrolled(account, "epoch-1", EnrollmentDisclosure.VERSION))
        val withdrawInvoked = CompletableDeferred<Unit>()
        val withdrawAnswer = CompletableDeferred<VoiceSharingMutationResult>()
        val controller = controller(store, withdrawAnswer, withdrawInvoked)

        val outcome = async { controller.withdraw() }
        withdrawInvoked.await()

        // The server answer is STILL pending: the durable record must already be the local stop.
        assertEquals(
            "the WITHDRAWN record is written at tap time, before the answer",
            SharingChoiceState.WITHDRAWN,
            store.read(account)?.state,
        )
        assertNull("and admission refuses on the same record", store.enrolledChoiceFor(account))

        withdrawAnswer.complete(
            VoiceSharingMutationResult.Applied(
                VoiceSharingAccountState().parseProjection(
                    "{\"schema_version\":1,\"plan\":\"free\",\"voice_sharing_enrolled\":false," +
                        "\"enrollment_epoch\":null,\"accepted_disclosure_version\":null," +
                        "\"withdrawal_state\":\"withdrawn\"}",
                )!!,
            ),
        )
        assertTrue(outcome.await() is EnrollmentOutcome.Applied)
        assertNull("the stop still refuses admission after the answer", store.enrolledChoiceFor(account))
    }

    @Test
    fun `a failed withdrawal leaves the WITHDRAWN record standing`() = runBlocking {
        val store = store()
        assertTrue("PREMISE: enrolled with provenance", store.recordEnrolled(account, "epoch-1", EnrollmentDisclosure.VERSION))
        val withdrawInvoked = CompletableDeferred<Unit>()
        val withdrawAnswer = CompletableDeferred<VoiceSharingMutationResult>()
        val controller = controller(store, withdrawAnswer, withdrawInvoked)

        val outcome = async { controller.withdraw() }
        withdrawInvoked.await()
        withdrawAnswer.complete(VoiceSharingMutationResult.Failure)

        assertTrue(outcome.await() is EnrollmentOutcome.Failed)
        assertEquals(
            "a failed server withdrawal must not release the local stop",
            SharingChoiceState.WITHDRAWN,
            store.read(account)?.state,
        )
        assertNull("admission stays refused", store.enrolledChoiceFor(account))
    }

    @Test
    fun `an offline withdrawal leaves the WITHDRAWN record standing`() = runBlocking {
        val store = store()
        assertTrue("PREMISE: enrolled with provenance", store.recordEnrolled(account, "epoch-1", EnrollmentDisclosure.VERSION))
        // Offline is the same failure the operations layer reports: no network answer at all.
        val controller = EnrollmentController(
            enrollOperation = { _, _ -> VoiceSharingMutationResult.Failure },
            withdrawOperation = { _, _, _ -> VoiceSharingMutationResult.Failure },
            deleteOperation = { false },
            clearLocalPending = {},
            recordLocalWithdrawal = { store.recordWithdrawn(account) },
            ownerSession = { 1L },
        )

        val outcome = controller.withdraw()

        assertTrue(outcome is EnrollmentOutcome.Failed)
        assertEquals(
            "offline must not release the local stop",
            SharingChoiceState.WITHDRAWN,
            store.read(account)?.state,
        )
        assertNull("admission stays refused", store.enrolledChoiceFor(account))
    }

    @Test
    fun `a stale enrolled refresh cannot turn admission back on`() = runBlocking {
        val store = store()
        assertTrue("PREMISE: enrolled with provenance", store.recordEnrolled(account, "epoch-1", EnrollmentDisclosure.VERSION))
        val withdrawInvoked = CompletableDeferred<Unit>()
        val withdrawAnswer = CompletableDeferred<VoiceSharingMutationResult>()
        val controller = controller(store, withdrawAnswer, withdrawInvoked)

        val outcome = async { controller.withdraw() }
        withdrawInvoked.await()
        assertEquals("PREMISE: the off request is still pending, the stop is already written", SharingChoiceState.WITHDRAWN, store.read(account)?.state)

        // A stale projection/enrolled answer arrives through the operations refresh path while the
        // off request is still pending. It must be discarded: a GET never releases a WITHDRAWN stop.
        val state = VoiceSharingAccountState()
        val ops = VoiceSharingAccountOperations(
            api = FakeVoiceSharingApi(
                "{\"schema_version\":1,\"plan\":\"free\",\"voice_sharing_enrolled\":true," +
                    "\"enrollment_epoch\":\"epoch-stale\",\"accepted_disclosure_version\":\"${EnrollmentDisclosure.VERSION}\"," +
                    "\"withdrawal_state\":\"active\"}",
            ),
            state = state,
            currentAccountName = { account },
            aurisToken = object : au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisScopedTokenProviding {
                override suspend fun currentToken(): String? = "auris-token"
                override fun <T> withCurrentCachedToken(block: (String?) -> T): T = block("auris-token")
            },
            onCredentialInvalid = {},
            savedSharingChoice = store,
        )
        assertFalse("the stale enrolled refresh must be discarded", ops.refreshProjection())
        assertEquals(
            "the durable local stop stands",
            SharingChoiceState.WITHDRAWN,
            store.read(account)?.state,
        )
        assertNull("the decision refuses admission", store.enrolledChoiceFor(account))

        withdrawAnswer.complete(VoiceSharingMutationResult.Failure)
        assertTrue(outcome.await() is EnrollmentOutcome.Failed)
        assertNull("and it stays refused after the failed answer", store.enrolledChoiceFor(account))
    }

    @Test
    fun `a fresh opt-in is the only path that releases the stop`() = runBlocking {
        // The WITHDRAWN record is the local stop. Only an explicit new opt-in tap may release it:
        // the enrollment PUT's own answer carries the ENROLLED projection the user asked for, and
        // persisting it turns admission back on. Everything else (failed answers, offline, stale
        // refreshes) is covered by the cases above and must leave the stop standing.
        val store = store()
        assertTrue("PREMISE: enrolled with provenance", store.recordEnrolled(account, "epoch-1", EnrollmentDisclosure.VERSION))
        assertTrue("PREMISE: the user opted out", store.recordWithdrawn(account))
        assertNull("PREMISE: the stop refuses admission", store.enrolledChoiceFor(account))

        val state = VoiceSharingAccountState()
        val ops = VoiceSharingAccountOperations(
            api = FakeVoiceSharingApi(
                "{\"schema_version\":1,\"plan\":\"free\",\"voice_sharing_enrolled\":true," +
                    "\"enrollment_epoch\":\"epoch-2\",\"accepted_disclosure_version\":\"${EnrollmentDisclosure.VERSION}\"," +
                    "\"withdrawal_state\":\"active\"}",
            ),
            state = state,
            currentAccountName = { account },
            aurisToken = object : au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisScopedTokenProviding {
                override suspend fun currentToken(): String? = "auris-token"
                override fun <T> withCurrentCachedToken(block: (String?) -> T): T = block("auris-token")
            },
            onCredentialInvalid = {},
            savedSharingChoice = store,
        )

        assertTrue("the fresh opt-in applies", ops.enroll(EnrollmentDisclosure.VERSION) is VoiceSharingMutationResult.Applied)
        assertEquals(
            "the opt-in's own answer releases the durable stop",
            SharingChoiceState.ENROLLED,
            store.read(account)?.state,
        )
        assertTrue("admission admits again on the released record", store.enrolledChoiceFor(account) != null)
    }

    /** A real Retrofit-shaped API that serves one fixed projection without a server. */
    private class FakeVoiceSharingApi(private val projectionBody: String) : VoiceSharingAccountApi {
        private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

        override suspend fun getVoiceSharing(bearer: String?): Response<okhttp3.ResponseBody> = Response.success(200, projectionBody.toResponseBody(jsonMediaType))

        override suspend fun putVoiceSharing(bearer: String?, body: okhttp3.RequestBody): Response<okhttp3.ResponseBody> = Response.success(200, projectionBody.toResponseBody(jsonMediaType))

        override suspend fun deleteData(bearer: String?): Response<okhttp3.ResponseBody> = Response.success(204, "".toResponseBody(jsonMediaType))
    }
}
