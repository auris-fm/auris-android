package au.com.shiftyjelly.pocketcasts.voicecontrol.engine

import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.CloudAnswerBargeIn

/** Sequence marker for "no capture" in the handover state. */
internal const val NO_HANDOVER_SEQ: Long = -1L

/** Invocation-token id for "no claim recorded". */
internal const val NO_CLAIM_TOKEN: Long = -1L

/**
 * THE ONE HOLD OWNER (voice-intents.md, "A barge-in takes over the hold"): every handover-hold
 * decision — onset-verdict apply, busy-drop give-back, capture end, cloud claim, unclaimed
 * settlement, stop — runs inside ONE fair mutex, so decisions are granted strictly one at a
 * time, IN THE ORDER THE CALLERS REQUEST THE LOCK. (A fair mutex orders lock requests, not
 * facts; callers that need two decisions taken together get them under one acquisition, which
 * is why a rejected capture's read-and-end is one call.)
 *
 * The state below is plain (no atomics) because the mutex makes every access exclusive.
 *
 * Decisions run on the callers' own coroutines, so nothing is left running when the engine's
 * scope is a virtual-time test scope, and a decision made from a cancelled cleanup path still
 * completes (the non-cancellable wrapper).
 *
 * THE BINDING IS A PAIR (seq plus the capture's own id): the id is decided before the verdict
 * can apply (the engine snapshots its per-capture identity at the verdict's launch — a refused
 * voice-sharing admission has no context id, so the identity is generated per capture), stored
 * and restored WITH the seq, and every release names the bound capture's own id. The null
 * release-everything form is never sent (asserted suite-wide in EngineHandoverReleaseTest).
 */
internal class HandoverHoldOwner(
    private val bargeIn: () -> CloudAnswerBargeIn?,
) {
    /** Fair: decisions are granted in first-come, first-served order. */
    private val mutex = Mutex()

    /** Set once stop() decided; every later decision is refused. */
    private var stopped = false

    // THE OWNER'S STATE — plain fields, mutex-exclusive access only. The binding and its
    // displaced predecessor are each a PAIR (seq plus capture id): the pair is set together and
    // restored together, so every release — end, give-back failure, stop — names the bound
    // capture's OWN id and the null release-everything form is never sent by this owner.
    private var binding: Long = NO_HANDOVER_SEQ
    private var bindingCaptureId: UUID? = null
    private var superseded: Long = NO_HANDOVER_SEQ
    private var supersededCaptureId: UUID? = null
    private var droppedPending: Long = NO_HANDOVER_SEQ
    private var recognitionInFlight: Long = NO_HANDOVER_SEQ
    private var claimedId: Long = NO_CLAIM_TOKEN

    /** Run [block] under the mutex; when stop already decided, return [default] instead. */
    private suspend fun <T> locked(default: T, block: suspend () -> T): T = withContext(NonCancellable) {
        mutex.withLock {
            if (stopped) default else block()
        }
    }

    /** THE VERDICT APPLY: this capture's onset took the hold. [captureId] is the capture's own
     *  id, snapshotted BEFORE the verdict job was launched — so a verdict binds its own
     *  capture's id even when the collector has moved on, and no decision ever races the
     *  collector for the id. */
    suspend fun verdictApplied(seq: Long, captureId: UUID?) = locked(Unit) {
        if (droppedPending == seq) {
            // THE TAKEOVER NEVER APPLIED at drop time: the binding is unchanged since the drop —
            // still the displaced capture's (or empty). A stale seq left by an EARLIER handover
            // is not a fact about THIS hold: a named capture keeps the hold (its end releases);
            // empty, it releases at once.
            droppedPending = NO_HANDOVER_SEQ
            if (binding == NO_HANDOVER_SEQ) {
                // Nothing displaced to give it back to: the DROPPED capture's own id is the
                // release's name — never the null release-everything form.
                bargeIn()?.releaseHandedOverHold(captureId)
            }
        } else {
            supersededCaptureId = bindingCaptureId
            superseded = binding
            bindingCaptureId = captureId
            binding = seq
        }
    }

    /** THE BUSY-DROP: this capture never reaches an end that could release. */
    suspend fun busyDropped(seq: Long, verdictPending: Boolean) = locked(Unit) {
        if (binding == seq) {
            // GIVE THE HOLD BACK: the displaced capture keeps it only if it is still recognising
            // — its end decision will then release. A displaced capture that already ended
            // cannot hold it, so release at once. Under the mutex both facts are seen in
            // arrival order, so no re-check is needed.
            val previous = superseded
            val previousCaptureId = supersededCaptureId
            val boundCaptureId = bindingCaptureId
            superseded = NO_HANDOVER_SEQ
            supersededCaptureId = null
            binding = NO_HANDOVER_SEQ
            bindingCaptureId = null
            if (previous != NO_HANDOVER_SEQ && previous == recognitionInFlight) {
                binding = previous
                bindingCaptureId = previousCaptureId
            } else {
                releaseAtOnce(boundCaptureId)
            }
        } else if (verdictPending) {
            droppedPending = seq
        }
    }

    /** THE RECOGNITION STARTED: this capture is the one in flight. */
    suspend fun recognitionStarted(seq: Long) = locked(Unit) {
        recognitionInFlight = seq
    }

    /** THE CAPTURE ENDED (transcribed or VAD-rejected). A capture that READ as retained — the
     *  binding named it when its recognition started — releases at its end under its capture
     *  id, even if a later onset superseded the binding meanwhile (the sink owner-checks
     *  claims). A capture that never read as retained releases nothing. [readRetained] null
     *  means the owner computes the fact under this same lock (the rejected path's read and end
     *  must be one decision). */
    suspend fun captureEnded(seq: Long, readRetained: Boolean?, captureId: UUID?) = locked(Unit) {
        if (recognitionInFlight == seq) recognitionInFlight = NO_HANDOVER_SEQ
        val retained = readRetained ?: binds(seq)
        if (retained) {
            // THE RELEASE NAMES THE BOUND CAPTURE'S OWN ID: the pair's id when this end is the
            // binding's, the displaced pair's id when this capture was displaced, and only
            // otherwise the event's own — never a null.
            val releaseId = when {
                binding == seq -> bindingCaptureId
                superseded == seq -> supersededCaptureId
                else -> captureId
            }
            if (binding == seq) {
                binding = NO_HANDOVER_SEQ
                bindingCaptureId = null
            }
            bargeIn()?.releaseHandedOverHold(releaseId)
        }
    }

    /** THE UNCLAIMED SETTLEMENT: only the claim THIS engine recorded is released — by the
     *  CLAIM'S OWN ID, independent of invocation tokens (a refused admission produces none). */
    suspend fun unclaimedSettlement(claimId: Long, captureId: UUID?) = locked(Unit) {
        if (claimedId == claimId) {
            claimedId = NO_CLAIM_TOKEN
            bargeIn()?.releaseUnclaimedHandover(captureId)
        }
    }

    /** Whether the binding named [seq] — answered under the mutex, so this read is a decision
     *  like every other and can never race a pending verdict or give-back. THE EMPTY BINDING
     *  IS NO CAPTURE: the "no capture" seq is never retained, so a holdless read can never
     *  pass as retained. */
    suspend fun isRetained(seq: Long): Boolean = locked(false) { binds(seq) }

    /** THE ONE RULE for "this capture read as retained": the binding names it, and an empty
     *  binding is no capture. Every reader calls this, so they cannot drift apart. */
    private fun binds(seq: Long) = seq != NO_HANDOVER_SEQ && binding == seq

    /** THE CLOUD CLAIM: decided under the mutex in order. True when the binding named this
     *  capture AND the sink held a waiting handover for it. A stop() that already decided
     *  refuses: no claim can outlive the session. */
    suspend fun claim(seq: Long, claimId: Long, captureId: UUID?): Boolean = locked(false) {
        val accepted = binding == seq && bargeIn()?.claimHandedOverHold(captureId) == true
        if (accepted) claimedId = claimId
        accepted
    }

    /** THE LAST-RESORT STOP RELEASE: whatever is still bound releases, NAMED BY ITS OWN
     *  capture id — never the release-everything form, so a LATER session's hold is not this
     *  stop's to free. The sink owner-checks the id. Every later decision is refused: no
     *  decision can follow a stop. */
    suspend fun stop() = locked(Unit) {
        stopped = true
        if (binding != NO_HANDOVER_SEQ) {
            bargeIn()?.releaseHandedOverHold(bindingCaptureId)
        }
        binding = NO_HANDOVER_SEQ
        bindingCaptureId = null
        superseded = NO_HANDOVER_SEQ
        supersededCaptureId = null
        droppedPending = NO_HANDOVER_SEQ
        claimedId = NO_CLAIM_TOKEN
    }

    /** Releases the still-bound hold; the id is the CALLER's captured binding id, never a
     *  read of the binding the caller has already cleared — a null here would be the
     *  release-everything form, which strands a named Waiting hold until stop. */
    private suspend fun releaseAtOnce(captureId: UUID?) {
        binding = NO_HANDOVER_SEQ
        bindingCaptureId = null
        bargeIn()?.releaseHandedOverHold(captureId)
    }
}
