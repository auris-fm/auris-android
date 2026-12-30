package au.com.shiftyjelly.pocketcasts.voicecontrol.upload.enrollment

import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.account.VoiceSharingMutationResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What the Settings enrollment surface is allowed to know about an operation in progress or just
 * finished. Deliberately narrow: the UI must never be able to claim a server-side completion it has
 * not observed.
 */
sealed interface EnrollmentState {
    data object Idle : EnrollmentState

    /** A membership mutation is in flight. The server has not confirmed anything yet. */
    data object Pending : EnrollmentState

    /** Last operation was applied by the server. */
    data object Applied : EnrollmentState

    /**
     * The server-side operation did not complete. Reported honestly as failed — NOT as "not sharing".
     * Note this says nothing about local collection: turning sharing off clears local pending work
     * immediately, so collection has already stopped regardless of this outcome.
     */
    data object Failed : EnrollmentState
}

sealed interface EnrollmentOutcome {
    /**
     * Which action and which account produced this result.
     *
     * Settings applies SIDE EFFECTS on an outcome (recording or releasing the durable stop), and an
     * outcome with no identity cannot be checked against the state at application time. Without this,
     * a delayed result from an action the user has since replaced - or from a previous account - can
     * re-record a stop the newer opt-in already cleared, or clear a stop that belongs to someone else.
     */
    val attempt: MutationFence.Attempt?

    data class Applied(val state: EnrollmentState, override val attempt: MutationFence.Attempt? = null) : EnrollmentOutcome
    data class Failed(val state: EnrollmentState, override val attempt: MutationFence.Attempt? = null) : EnrollmentOutcome

    /** Refused locally before any network call (e.g. no accepted disclosure). */
    data class Refused(val reason: String, override val attempt: MutationFence.Attempt? = null) : EnrollmentOutcome

    /**
     * A newer action or an account switch made this result irrelevant. NOT an error: the operation
     * may well have succeeded server-side, but reporting it would describe a state the user has since
     * moved past (or does not belong to this account).
     */
    data object Superseded : EnrollmentOutcome {
        override val attempt: MutationFence.Attempt? = null
    }
}

/**
 * The seam between the account operations and the Settings UI
 * (plan `docs/plans/android/voice-recording-uploads.md`, Task 2 + the UI shell item).
 *
 * Two rules this class exists to enforce, both user-facing:
 *
 * 1. **Turning sharing off stops collection at the instant of the tap.** [clearLocalPending] runs
 *    BEFORE the withdrawal request is awaited, because a user who withdraws must not keep
 *    contributing while a round trip completes. The server's answer changes the reported status, not
 *    whether we stopped collecting.
 * 2. **A conflicted opt-in is never replayed.** A 409 means the membership moved underneath us; the
 *    caller surfaces the conflict and requires a fresh user action, because silently retrying would
 *    enroll somebody who did not just ask again.
 *
 * The off is ONE operation (the Voice Sharing spec): `DELETE /data` withdraws membership and deletes the
 * accepted recordings together. There is no separate delete workflow.
 */
class EnrollmentController(
    /**
     * Both operations take the [applyUnderGuard] fence: the effects they apply are handed THROUGH
     * it, so the currency decision and the effects run as ONE fence critical section (Reviewer on
     * `561d3c5b6e`: a bare check released the fence lock before publish/persist, leaving a
     * check-then-write gap against `supersedeAndIssue`). The withdrawal still does not queue behind
     * an in-flight enrollment (deliberate), so two PUTs can be in flight; the enrollment's answer
     * consults the fence at its effects, not trusting its issue.
     */
    private val enrollOperation: suspend (acceptedDisclosureVersion: String, applyUnderGuard: (() -> Boolean) -> Boolean) -> VoiceSharingMutationResult,
    private val withdrawOperation: suspend (applyUnderGuard: (() -> Boolean) -> Boolean, admittedAccount: String?, admittedSession: Long?) -> VoiceSharingMutationResult,
    private val clearLocalPending: () -> Unit,
    /**
     * Whether an off is still to be sent for [account] (the Voice Sharing spec): a later on is sent only
     * after the off's own confirmed answer, so an opt-in tap while the off is pending is refused
     * locally rather than racing the deletion.
     */
    private val pendingOffExists: (account: String?) -> Boolean = { false },
    /**
     * Writes the durable WITHDRAWN record for the current account, synchronously, BEFORE the
     * withdrawal request is issued. The saved WITHDRAWN record is the local stop: it must be in
     * place while the request is in flight and after it fails, so no stale ENROLLED record resumes
     * admission. Returns true when the record is durably in place.
     */
    private val recordLocalWithdrawal: (account: String?) -> Boolean = { false },
    /** Owner session each operation is issued under; a change drops in-flight results. */
    private val ownerSession: () -> Long,
    /**
     * The account name of the live session, or null. Presence is resolved from the ACTUAL account,
     * never from the generation alone: a signed-in cold start has a live account while the
     * generation is still 0, and a tap then must still be admitted.
     */
    private val liveAccount: () -> String? = { null },
    /**
     * Runs a block under the OWNER transaction, so an account/session transition cannot interleave
     * with a currency decision and its effect (reviewer e313b32c). Absent in tests that have no owner
     * authority; the fence lock still applies, but only the owner transaction makes the session
     * reading atomic WITH the transition that changes it.
     */
    private val underOwnerTransaction: ((() -> Any?) -> Any?)? = null,
    private val fence: MutationFence = MutationFence(),
) {
    private fun sessionLive(): Long = ownerSession()

    private val mutableState = MutableStateFlow<EnrollmentState>(EnrollmentState.Idle)
    val state: StateFlow<EnrollmentState> = mutableState.asStateFlow()

    /**
     * Enroll with an ACCEPTED disclosure version. A blank version is refused locally: the contract
     * requires the accepted version to be sent, and enrolling without a recorded disclosure would
     * bypass the consent this whole surface exists to collect.
     */
    suspend fun enroll(acceptedDisclosureVersion: String): EnrollmentOutcome {
        // A later on goes out only after the earlier off was confirmed (the Voice Sharing spec): the
        // pending off belongs to THIS account, and enrolling over it would race the deletion.
        if (pendingOffExists(liveAccount())) {
            return EnrollmentOutcome.Refused("an unanswered off is still pending for this account", fence.peek())
        }
        if (acceptedDisclosureVersion.isBlank()) {
            return EnrollmentOutcome.Refused(
                "enrollment requires an accepted disclosure version",
                fence.peek(),
            )
        }
        mutableState.value = EnrollmentState.Pending
        val attempt = fence.issue(ownerSession())
        // THE GUARD IS THE CRITICAL SECTION (the no-check-then-write-gap rule): the operations hand their
        // publish+persist THROUGH this function, and applyIfCurrent runs the decision AND the
        // effects under the fence's own lock. A supersession issued between validation and
        // publication cannot interleave — it waits for the section, and the newer intent wins from
        // the next guarded apply onward. Lock order stays owner -> fence.
        val applyUnderGuard: (() -> Boolean) -> Boolean = { effect ->
            fence.applyIfCurrent(attempt, ::sessionLive, effect = effect) != null
        }
        val result = fence.serialize { enrollOperation(acceptedDisclosureVersion, applyUnderGuard) }
        // A superseded or cross-session result is DROPPED, not applied: applying it would let a slow
        // enrollment flip the UI back to "sharing on" after the user turned sharing off, or write one
        // account's outcome onto another's screen.
        //
        // Compare against the session the attempt was ISSUED under, not a fresh read: re-reading here
        // would return the NEW account and make the check trivially true, which is exactly how this
        // leaked one account's outcome onto another's screen the first time.
        if (!fence.isCurrent(attempt, ownerSession)) return EnrollmentOutcome.Superseded
        val settled = when (result) {
            is VoiceSharingMutationResult.Applied -> EnrollmentState.Applied

            // Unreachable from enroll (the off is the withdrawal's answer), exhaustive anyway.
            is VoiceSharingMutationResult.OffApplied -> EnrollmentState.Applied

            VoiceSharingMutationResult.Failure -> EnrollmentState.Failed
        }
        mutableState.value = settled
        return when (result) {
            is VoiceSharingMutationResult.Applied -> EnrollmentOutcome.Applied(settled, attempt)
            is VoiceSharingMutationResult.OffApplied -> EnrollmentOutcome.Applied(settled, attempt)
            VoiceSharingMutationResult.Failure -> EnrollmentOutcome.Failed(settled, attempt)
        }
    }

    /**
     * Whether [outcome] still describes the authoritative action for the live account RIGHT NOW.
     *
     * Settings applies durable side effects on an outcome (recording or releasing the global stop),
     * and it must decide that AT APPLICATION TIME, not from what was true when the call returned. A
     * newer action issued in between makes this false, and so does an account switch - the stop is
     * global, so releasing it on behalf of an account that is no longer signed in would resume
     * collection for somebody else.
     */
    fun stillApplies(outcome: EnrollmentOutcome): Boolean {
        if (outcome is EnrollmentOutcome.Superseded) return false
        val attempt = outcome.attempt ?: return false
        return fence.isCurrent(attempt, ownerSession)
    }

    /**
     * Applies a durable side effect for [outcome], or applies NOTHING.
     *
     * Use this instead of [stillApplies] followed by an effect. The two-step form has a gap the
     * reviewer named: `issue`/`supersede`/account change do not hold any caller-side lock, so between
     * the check and the effect the world can move, and the effect then lands on state the decision no
     * longer describes. Here the decision and the effect run inside the fence's own critical section,
     * the same one its mutations take.
     *
     * Returns true if the effect ran.
     */
    fun <T> applyForOutcome(outcome: EnrollmentOutcome, effect: () -> T): T? {
        if (outcome is EnrollmentOutcome.Superseded) return null
        val attempt = outcome.attempt ?: return null

        // The controller stores the owner scope non-generically; here it is narrowed to this call's
        // effect type. The scope only wraps the call, never inspects the value, so the cast is sound.
        @Suppress("UNCHECKED_CAST")
        val scoped = underOwnerTransaction as ((() -> T?) -> T?)?
        return fence.applyIfCurrent(
            attempt = attempt,
            liveSession = ownerSession,
            underOwnerTransaction = scoped,
            effect = effect,
        )
    }

    /**
     * THE TAP-TIME ADMISSION STEP: supersede older enrollment effects, then write
     * the durable WITHDRAWN record — synchronously, bound to the tapped session, before any async
     * work starts. The returned admission MUST be carried into [withdraw] so the request reuses the
     * SAME attempt instead of issuing a second intent (a second supersede would invalidate the
     * admission itself). Returns null when no live session exists to bind the stop to.
     */
    fun admitWithdrawal(): WithdrawalAdmission? {
        val scoped = underOwnerTransaction
        val step: () -> WithdrawalAdmission? = {
            val session = ownerSession()
            // Presence comes from the REAL account: a signed-in cold start has generation 0. A tap
            // WITHOUT a live account never becomes a bound admission — it falls back to the
            // unbound legacy path, so it can never bind the request to a user who signs in later.
            val account = liveAccount()
            if (account.isNullOrBlank()) {
                null
            } else {
                val attempt = fence.supersedeAndIssue(session)
                WithdrawalAdmission(attempt, session, account, recordLocalWithdrawal(account))
            }
        }
        return if (scoped != null) scoped { step() } as WithdrawalAdmission? else step()
    }

    /**
     * Withdraw the CURRENT enrollment. The epoch is deliberately not a parameter: the account layer
     * captures it from the fresh projection inside its owner transaction, so the withdrawal always
     * targets the enrollment that was current at issue time rather than one the caller remembered.
     *
     * Local clearing happens FIRST and unconditionally: even if the network call fails, we have
     * already stopped collecting, and the failure is reported as a server-side status rather than as
     * a reason collection might resume.
     */
    suspend fun withdraw(admission: WithdrawalAdmission? = null): EnrollmentOutcome {
        // ORDER MATTERS: before the request, not after. A later clear would keep collecting for the
        // duration of the round trip, which is exactly the state the user just asked to leave.
        clearLocalPending()
        // THE LOCAL STOP IS THE DURABLE WITHDRAWN RECORD. When the tap-time admission already wrote
        // it and superseded older intents (the Settings entry point always passes [admission]), the
        // request carries THAT attempt: issuing a second intent here would supersede the admission
        // itself. Without an admission (legacy callers), this path writes and supersedes itself.
        if (admission?.recorded != true) {
            // LEGACY CALL (no admission): the local stop still lands synchronously for the CURRENT
            // account, exactly as it did before admissions existed.
            recordLocalWithdrawal(admission?.account ?: liveAccount())
        }
        mutableState.value = EnrollmentState.Pending
        val attempt = admission?.attempt ?: fence.supersedeAndIssue(ownerSession())
        // NOT serialized behind the enrollment lock. Serializing here would make the user's stop wait
        // for the very request they are stopping — the deadlock this control produced. The withdrawal
        // is already the newest intent, and the fence guarantees the older enrollment cannot apply, so
        // the two requests need not be ordered against each other.
        val result = withdrawOperation(
            { effect ->
                // Same critical-section guard as enroll: the withdrawal's effects also run under
                // the fence lock, so its answer cannot interleave with a newer intent's either.
                fence.applyIfCurrent(attempt, ::sessionLive, effect = effect) != null
            },
            admission?.account,
            admission?.ownerSession,
        )
        if (!fence.isCurrent(attempt, ownerSession)) return EnrollmentOutcome.Superseded
        val settled = when (result) {
            is VoiceSharingMutationResult.Applied -> EnrollmentState.Applied
            VoiceSharingMutationResult.OffApplied -> EnrollmentState.Applied
            VoiceSharingMutationResult.Failure -> EnrollmentState.Failed
        }
        mutableState.value = settled
        return when (result) {
            is VoiceSharingMutationResult.Applied -> EnrollmentOutcome.Applied(settled, attempt)
            is VoiceSharingMutationResult.OffApplied -> EnrollmentOutcome.Applied(settled, attempt)
            VoiceSharingMutationResult.Failure -> EnrollmentOutcome.Failed(settled, attempt)
        }
    }
}

/** A tap-time withdrawal admission: the fence attempt the request must carry, its session, and whether the durable WITHDRAWN record landed. */
data class WithdrawalAdmission(
    val attempt: MutationFence.Attempt,
    val ownerSession: Long,
    /** The account that received the tap; the request is issued for THIS identity or refused. */
    val account: String?,
    val recorded: Boolean,
)
