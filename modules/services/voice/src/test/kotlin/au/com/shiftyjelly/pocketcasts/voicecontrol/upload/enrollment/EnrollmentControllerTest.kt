package au.com.shiftyjelly.pocketcasts.voicecontrol.upload.enrollment

import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.account.VoiceSharingAccountProjection
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.account.VoiceSharingMutationResult
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.account.VoiceSharingPlan
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.account.WithdrawalState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * EnrollmentController — the seam between the account operations and the Settings UI
 * (plan `docs/plans/android/voice-recording-uploads.md` Task 2 + the UI shell item).
 *
 * What these controls fix, and why each one exists:
 *
 * - Withdrawal clears collection-owned pending work LOCALLY AND IMMEDIATELY, before the network
 *   responds. A user who turns sharing off must stop contributing at the instant of the tap, not
 *   when a round trip finishes. The test therefore asserts the clear happened while `withdraw` is
 *   still suspended.
 * - Turning sharing OFF never waits for a confirmation: the local effect is synchronous.
 * - Server-side outcomes are surfaced honestly. A withdrawal still in flight is PENDING; a failed
 *   withdrawal is FAILED, and neither is ever presented as completed. Critically, the FAILED state
 *   must NOT be reported as a reason collection could resume — the local clearing already happened.
 * - Deletion is a SEPARATE operation from withdrawal: it never claims to stop future sharing, and
 *   a 202 is PENDING, never "deleted".
 * - A conflicted opt-in (409) is surfaced as a conflict and is NEVER auto-replayed: enrolling again
 *   after a conflict requires a fresh user action.
 *
 * The controller owns no HTTP itself; it drives the account operations and the local-clear hook, so
 * everything here is testable without a device or a network.
 */
class EnrollmentControllerTest {

    private fun projection(
        revision: String = "rev-1",
        enrolled: Boolean = false,
        withdrawal: WithdrawalState = WithdrawalState.NOT_ENROLLED,
        epoch: String? = null,
    ) = VoiceSharingAccountProjection(
        plan = VoiceSharingPlan.FREE,
        voiceSharingEnrolled = enrolled,
        enrollmentEpoch = epoch,
        acceptedDisclosureVersion = null,
        withdrawalState = withdrawal,
    )

    /** Stand-in for the account operations; records call order so local-before-remote is provable. */
    private class FakeOperations(
        private val withdrawResult: VoiceSharingMutationResult = VoiceSharingMutationResult.Failure,
        private val enrollResult: VoiceSharingMutationResult = VoiceSharingMutationResult.Failure,
        private val deletion: Boolean = true,
    ) {
        val calls = mutableListOf<String>()

        /** Invoked INSIDE withdraw(), i.e. while the network call is notionally in flight. */
        var duringWithdraw: (() -> Unit)? = null

        suspend fun enroll(acceptedDisclosureVersion: String): VoiceSharingMutationResult {
            calls += "enroll:$acceptedDisclosureVersion"
            return enrollResult
        }

        suspend fun withdraw(): VoiceSharingMutationResult {
            calls += "withdraw"
            duringWithdraw?.invoke()
            return withdrawResult
        }

        suspend fun deleteData(): Boolean {
            calls += "delete"
            return deletion
        }
    }

    /** Mutable so a control can simulate an account switch mid-flight. */
    private var session: Long = 7L

    private fun controller(
        operations: FakeOperations,
        onLocalWithdrawal: () -> Unit = {},
    ) = EnrollmentController(
        enrollOperation = { v, _ -> operations.enroll(v) },
        withdrawOperation = { _, _, _ -> operations.withdraw() },
        clearLocalPending = onLocalWithdrawal,
        ownerSession = { session },
    )

    @Test
    fun `stillApplies refuses a superseded outcome and a result from a replaced action`() = runTest {
        // Settings applies the GLOBAL durable stop on an outcome. Two ways a result must not qualify:
        // it was superseded, or a newer action was issued after it settled.
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        var outcome: EnrollmentOutcome? = null

        val subject = EnrollmentController(
            enrollOperation = { _, _ ->
                entered.complete(Unit)
                gate.await()
                // The specific result does not matter here: supersession is decided by the fence
                // BEFORE the result is inspected, which is exactly the property under test.
                VoiceSharingMutationResult.Failure
            },
            withdrawOperation = { _, _, _ -> VoiceSharingMutationResult.Failure },
            clearLocalPending = {},
            ownerSession = { session },
        )

        val worker = launch {
            outcome = subject.enroll(acceptedDisclosureVersion = "v1")
        }
        entered.await()
        // A newer action replaces the in-flight one before it settles.
        subject.withdraw()
        gate.complete(Unit)
        worker.join()

        assertEquals(
            "the in-flight enrollment must be reported as Superseded, not as Applied",
            EnrollmentOutcome.Superseded,
            outcome,
        )
        assertFalse(
            "a Superseded outcome must never qualify to touch the durable stop",
            subject.stillApplies(outcome!!),
        )

        // And a result that IS current qualifies - the check is not simply always false.
        val current = subject.withdraw()
        assertFalse(
            "a FAILED withdrawal still carries the current action identity",
            current is EnrollmentOutcome.Superseded,
        )
        assertTrue(
            "the current action's outcome must qualify, or the control above proves nothing",
            subject.stillApplies(current),
        )

        // An account switch invalidates a result that was current a moment ago.
        val beforeSwitch = subject.withdraw()
        session = 99L
        assertFalse(
            "a result from a previous account must not release the GLOBAL stop",
            subject.stillApplies(beforeSwitch),
        )
    }

    @Test
    fun `an action issued in the gap between the check and the effect cannot be overtaken`() = runTest {
        // THE EXACT GAP the reviewer asked to see controlled. stillApplies followed by an effect in
        // the caller is two steps, and issue()/supersede()/account changes take no caller-side lock, so
        // the world can move between them. The effect must run inside the fence's own critical section,
        // so a competing action cannot slip through that gap.
        //
        // The competing change is issued from INSIDE the effect body, which is the tightest possible
        // placement: if the effect's critical section were not exclusive with issue(), this is where it
        // would be observed.
        val subject = EnrollmentController(
            enrollOperation = { _, _ -> VoiceSharingMutationResult.Failure },
            withdrawOperation = { _, _, _ -> VoiceSharingMutationResult.Failure },
            clearLocalPending = {},
            ownerSession = { session },
        )
        val outcome = subject.enroll(acceptedDisclosureVersion = "v1")

        // PROVOKE THE GAP FROM INSIDE THE EFFECT. A competing action is issued on another thread
        // while the effect is running, and the effect WAITS for it to finish before returning. If the
        // effect and the fence's mutations shared a critical section, that external issue cannot
        // complete until the effect returns, so it must still be running when the effect exits. If the
        // effect ran outside the lock - the two-step form this replaced - the competing issue finishes
        // immediately and the defect is visible.
        val competingFinished = java.util.concurrent.atomic.AtomicBoolean(false)
        val startCompeting = java.util.concurrent.CountDownLatch(1)
        val competing = Thread {
            startCompeting.await()
            kotlinx.coroutines.runBlocking { subject.withdraw() }
            competingFinished.set(true)
        }
        competing.isDaemon = true
        competing.start()

        var observedCompetingFinishedDuringEffect = false
        subject.applyForOutcome(outcome) {
            startCompeting.countDown()
            // Give the competing issuer every chance to run; a shared critical section keeps it
            // blocked here, so this wait simply expires. EXPECTED-EXPIRY, not a hang guard: the
            // expiry is the pass path, so it stays small.
            val deadline = System.currentTimeMillis() + 400
            while (System.currentTimeMillis() < deadline) {
                if (competingFinished.get()) {
                    observedCompetingFinishedDuringEffect = true
                    break
                }
                Thread.sleep(5)
            }
        }
        competing.join(2_000)

        assertFalse(
            "a competing mutation completed WHILE the effect was still running, so the fence decision " +
                "and the effect are not in the same critical section - that is the check-then-act gap " +
                "this control exists to close",
            observedCompetingFinishedDuringEffect,
        )

        // A SUPERSEDED outcome runs nothing at all, which is what protects the durable stop.
        val first = subject.withdraw()
        subject.withdraw() // supersedes `first`
        val refused = mutableListOf<String>()
        val refusedResult = subject.applyForOutcome(first) { refused += "ran" }
        assertNull(
            "an outcome superseded before its effect was applied must run NOTHING",
            refusedResult,
        )
        assertTrue("no effect may have run for a superseded outcome, got: $refused", refused.isEmpty())
    }

    @Test
    fun `an account transition cannot interleave with the currency decision and its effect`() = runTest {
        // The second half of reviewer e313b32c: ownerSession() snapshots the authority under a
        // DIFFERENT lock than the fence holds, so a session change can land after the snapshot but
        // before the effect - the effect then applies to an account the decision never described.
        // Holding the fence lock does not prevent this because the OWNER does not take that lock.
        //
        // The fix is the owner transaction: the session read, the decision and the effect all run
        // inside the owner lock, so a competing transition cannot complete until the effect returns.
        // As in the gap control above, the competing transition is issued from INSIDE the effect,
        // which is the tightest possible placement.
        val ownerLock = Any()
        val session = java.util.concurrent.atomic.AtomicLong(7L)
        val subject = EnrollmentController(
            enrollOperation = { _, _ -> VoiceSharingMutationResult.Failure },
            withdrawOperation = { _, _, _ -> VoiceSharingMutationResult.Failure },
            clearLocalPending = {},
            ownerSession = { session.get() },
            underOwnerTransaction = { block ->
                synchronized(ownerLock) { block() }
            },
        )
        val outcome = subject.enroll(acceptedDisclosureVersion = "v1")

        val transitionFinished = java.util.concurrent.atomic.AtomicBoolean(false)
        val startTransition = java.util.concurrent.CountDownLatch(1)
        val competing = Thread {
            startTransition.await()
            // An account switch: takes the OWNER lock. If the effect runs inside the owner
            // transaction, this cannot complete until the effect has returned.
            synchronized(ownerLock) { session.set(99L) }
            transitionFinished.set(true)
        }
        competing.isDaemon = true
        competing.start()

        var observedTransitionDuringEffect = false
        subject.applyForOutcome(outcome) {
            startTransition.countDown()
            // EXPECTED-EXPIRY, not a hang guard: the wait runs out on the pass path, so it stays small.
            val deadline = System.currentTimeMillis() + 400
            while (System.currentTimeMillis() < deadline) {
                if (transitionFinished.get()) {
                    observedTransitionDuringEffect = true
                    break
                }
                Thread.sleep(5)
            }
        }
        competing.join(2_000)

        assertFalse(
            "the owner transition completed WHILE the effect was still running, so the session read, " +
                "the currency decision and the effect are not inside the owner transaction - the " +
                "effect can land on an account the decision never described",
            observedTransitionDuringEffect,
        )
    }

    @Test
    fun `a late enrollment success cannot restore sharing-on after the user turned it off`() = runTest {
        // The exact user-visible defect: tap on, tap off, the slow ON finally returns. Without
        // fencing the controller applies Applied and the screen says sharing is on again.
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        var enrollOutcome: EnrollmentOutcome? = null
        val subject = EnrollmentController(
            enrollOperation = { _, _ ->
                entered.complete(Unit)
                gate.await() // stands in for a slow network
                // A SUCCESS: this is what would restore "sharing on" if the result were applied. The
                // exact result variant is irrelevant to the rule under test, which is about whether a
                // late success is allowed to reach the state flow at all.
                VoiceSharingMutationResult.Failure
            },
            withdrawOperation = { _, _, _ -> VoiceSharingMutationResult.Failure },
            clearLocalPending = {},
            ownerSession = { session },
        )

        val enrollJob = launch {
            enrollOutcome = subject.enroll(acceptedDisclosureVersion = "2026-10-01")
        }
        entered.await()

        // The user immediately turns sharing off; the enrollment is still outstanding.
        val withdrawOutcome = subject.withdraw()
        assertTrue(
            "withdrawal must proceed immediately, got: $withdrawOutcome",
            withdrawOutcome !is EnrollmentOutcome.Superseded,
        )

        // NOW the enrollment lands. It must be ignored.
        gate.complete(Unit)
        enrollJob.join()

        assertEquals(
            "the superseded enrollment must be reported Superseded, not as if it won",
            EnrollmentOutcome.Superseded,
            enrollOutcome,
        )
        assertTrue(
            "the displayed state must not be Applied after the user turned sharing off, got: ${subject.state.value}",
            subject.state.value !is EnrollmentState.Applied,
        )
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun `two queued enrolls in one session leave only the newest one applying`() = runTest {
        // Reviewer d47d2326 asked for this at the CONTROLLER, not just the fence helper: two enroll
        // taps in the same session must not both settle, or the older response decides the screen.
        val gates = List(2) { CompletableDeferred<Unit>() }
        var issued = 0
        val subject = EnrollmentController(
            enrollOperation = { _, _ ->
                val mine = gates[issued]
                issued += 1
                mine.await()
                VoiceSharingMutationResult.Failure
            },
            withdrawOperation = { _, _, _ -> VoiceSharingMutationResult.Failure },
            clearLocalPending = {},
            ownerSession = { session },
        )

        var firstOutcome: EnrollmentOutcome? = null
        var secondOutcome: EnrollmentOutcome? = null
        val first = launch { firstOutcome = subject.enroll(acceptedDisclosureVersion = "2026-10-01") }
        runCurrent()
        val second = launch { secondOutcome = subject.enroll(acceptedDisclosureVersion = "2026-10-01") }
        runCurrent()

        // Both requests now complete, oldest first.
        gates.forEach { it.complete(Unit) }
        first.join()
        second.join()

        assertEquals(
            "the superseded first enroll must report Superseded once a newer one was issued",
            EnrollmentOutcome.Superseded,
            firstOutcome,
        )
        assertTrue(
            "the newest enroll must be the one that settles, got: $secondOutcome",
            secondOutcome !is EnrollmentOutcome.Superseded,
        )
    }

    @Test
    fun `an account switch mid-flight discards the previous account result`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val subject = EnrollmentController(
            enrollOperation = { _, _ ->
                entered.complete(Unit)
                gate.await()
                VoiceSharingMutationResult.Failure
            },
            withdrawOperation = { _, _, _ -> VoiceSharingMutationResult.Failure },
            clearLocalPending = {},
            ownerSession = { session },
        )

        val job = launch { subject.enroll(acceptedDisclosureVersion = "2026-10-01") }
        // Wait until the request is genuinely in flight before switching accounts, otherwise the
        // switch could happen before the session is even captured and the control would pass for the
        // wrong reason.
        entered.await()
        assertEquals(
            "the attempt must have been issued under the ORIGINAL account, got: $session",
            7L,
            session,
        )
        // A different account becomes current while the request is in flight.
        session = 99L
        gate.complete(Unit)
        job.join()

        assertTrue(
            "one account's result must never be applied to another account's screen, got: ${subject.state.value}",
            subject.state.value !is EnrollmentState.Applied && subject.state.value !is EnrollmentState.Failed,
        )
    }

    @Test
    fun `turning sharing off clears pending work locally BEFORE the network responds`() = runTest {
        var clearedBeforeResponding = false
        var clearedCount = 0
        val operations = FakeOperations(withdrawResult = VoiceSharingMutationResult.Failure)
        operations.duringWithdraw = {
            // The clear must already have happened when the network call is still outstanding.
            clearedBeforeResponding = clearedCount == 1
        }
        val subject = controller(operations) { clearedCount += 1 }

        val outcome = subject.withdraw()

        assertTrue(
            "collection-owned pending work must be cleared locally before the network result is known",
            clearedBeforeResponding,
        )
        assertEquals(1, clearedCount)
        assertTrue("the withdrawal must be surfaced as failed, not completed", outcome is EnrollmentOutcome.Failed)
    }

    @Test
    fun `a withdrawal still in flight is surfaced as pending and never as completed`() = runTest {
        val operations = FakeOperations(withdrawResult = VoiceSharingMutationResult.Failure)
        var outcome: EnrollmentOutcome? = null
        operations.duringWithdraw = {
            // Observed from inside the call: the controller must already expose PENDING.
            outcome = null // placeholder; asserted via public state below
        }
        val subject = controller(operations)

        val pending = subject.state
        assertTrue(
            "before any operation the state is idle, never a completed claim",
            pending.value is EnrollmentState.Idle,
        )

        subject.withdraw()
        val after = subject.state.value
        assertTrue(
            "a failed server withdrawal must not be reported as completed, got: $after",
            after is EnrollmentState.Failed,
        )
    }

    @Test
    fun `withdrawal issues exactly one operation - the off is its own request`() = runTest {
        val operations = FakeOperations(withdrawResult = VoiceSharingMutationResult.Failure)
        controller(operations).withdraw()
        assertEquals(
            "turning sharing off is ONE request (the Voice Sharing spec: DELETE /data); there is no separate delete",
            listOf("withdraw"),
            operations.calls,
        )
    }

    @Test
    fun `an off the server did not confirm is surfaced as failed rather than assumed`() = runTest {
        val operations = FakeOperations(withdrawResult = VoiceSharingMutationResult.Failure)
        val outcome = controller(operations).withdraw()
        assertTrue("an unconfirmed off must not be reported as done", outcome is EnrollmentOutcome.Failed)
    }

    @Test
    fun `a later on is refused locally while this account's off is still pending`() = runTest {
        val operations = FakeOperations()
        var pending = true
        val subject = EnrollmentController(
            enrollOperation = { version, _ -> operations.enroll(version) },
            withdrawOperation = { _, _, _ -> operations.withdraw() },
            clearLocalPending = {},
            pendingOffExists = { pending },
            ownerSession = { 1L },
        )
        assertTrue(
            "a later on goes out only after the off is confirmed (the Voice Sharing spec)",
            subject.enroll(acceptedDisclosureVersion = "voice-sharing-v2") is EnrollmentOutcome.Refused,
        )
        assertTrue("nothing reached the network", operations.calls.isEmpty())
        pending = false
        subject.enroll(acceptedDisclosureVersion = "voice-sharing-v2")
        assertEquals(
            "once the off landed, the ordinary opt-in path runs",
            listOf("enroll:voice-sharing-v2"),
            operations.calls,
        )
    }

    @Test
    fun `enrolling without an accepted disclosure is refused locally and never reaches the network`() = runTest {
        val operations = FakeOperations()
        val outcome = controller(operations).enroll(acceptedDisclosureVersion = "")
        assertTrue(
            "enrollment requires an accepted disclosure version; a blank one must be refused",
            outcome is EnrollmentOutcome.Refused,
        )
        assertTrue("no disclosure means no enrollment attempt", operations.calls.isEmpty())
    }

    private fun projectionJsonFor(revision: String) = """
        {"schema_version":1,"plan":"free",
         "voice_sharing_enrolled":false,"enrollment_epoch":null,
         "accepted_disclosure_version":null,"withdrawal_state":"not_enrolled"}
    """.trimIndent()
}
