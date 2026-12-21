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
 * This replaces the per-thread CAS design whose superseded slot, dropped-pending slot and
 * in-flight tracker each needed a re-check patch every review round. The state below is plain
 * (no atomics) because the mutex makes every access exclusive.
 *
 * Decisions run on the callers' own coroutines, so nothing is left running when the engine's
 * scope is a virtual-time test scope, and a decision made from a cancelled cleanup path still
 * completes (the non-cancellable wrapper).
 *
 * SESSION SAFETY AT STOP: the owner remembers the capture id bound to the hold (from the
 * verdict and the recognition start), so the stop release names THAT capture instead of the
 * release-everything form — the sink owner-checks it, and a LATER session's hold (a different
 * capture id) can never be freed by an earlier session's stop.
 */
internal class HandoverHoldOwner(
    private val bargeIn: () -> CloudAnswerBargeIn?,
) {
    /** Fair: decisions are granted in first-come, first-served order. */
    private val mutex = Mutex()

    /** Set once stop() decided; every later decision is refused. */
    private var stopped = false

    // THE OWNER'S STATE — plain fields, mutex-exclusive access only.
    private var binding: Long = NO_HANDOVER_SEQ
    private var superseded: Long = NO_HANDOVER_SEQ
    private var droppedPending: Long = NO_HANDOVER_SEQ
    private var recognitionInFlight: Long = NO_HANDOVER_SEQ

    /** The capture id of the capture now in flight; the stop release names it when the binding
     *  is the one in flight. */
    private var inFlightCaptureId: UUID? = null
    private var claimedTokenId: Long = NO_CLAIM_TOKEN

    /** The capture id the stop release names: the bound capture's own, when known. */
    private var bindingCaptureIdForStop: UUID? = null

    /** Run [block] under the mutex; when stop already decided, return [default] instead. */
    private suspend fun <T> locked(default: T, block: suspend () -> T): T = withContext(NonCancellable) {
        mutex.withLock {
            if (stopped) default else block()
        }
    }

    /** THE VERDICT APPLY: this capture's onset took the hold. */
    suspend fun verdictApplied(seq: Long) = locked(Unit) {
        if (droppedPending == seq) {
            // THE TAKEOVER NEVER APPLIED at drop time: the binding is unchanged since the drop —
            // still the displaced capture's (or empty). A stale seq left by an EARLIER handover
            // is not a fact about THIS hold: a named capture keeps the hold (its end releases);
            // empty, it releases at once.
            droppedPending = NO_HANDOVER_SEQ
            if (binding == NO_HANDOVER_SEQ) releaseAtOnce()
        } else {
            superseded = binding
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
            superseded = NO_HANDOVER_SEQ
            binding = NO_HANDOVER_SEQ
            if (previous != NO_HANDOVER_SEQ && previous == recognitionInFlight) {
                binding = previous
            } else {
                releaseAtOnce()
            }
        } else if (verdictPending) {
            droppedPending = seq
        }
    }

    /** THE RECOGNITION STARTED: this capture is the one in flight, and its id is the name the
     *  stop release uses when the hold is bound to it. */
    suspend fun recognitionStarted(seq: Long, captureId: UUID?) = locked(Unit) {
        recognitionInFlight = seq
        inFlightCaptureId = captureId
        if (binding == seq) bindingCaptureIdForStop = captureId
    }

    /** THE CAPTURE ENDED (transcribed or VAD-rejected). A capture that READ as retained — the
     *  binding named it when its recognition started — releases at its end under its capture
     *  id, even if a later onset superseded the binding meanwhile (the sink owner-checks
     *  claims). A capture that never read as retained releases nothing. [readRetained] null
     *  means the owner computes the fact under this same lock (the rejected path's read and end
     *  must be one decision). */
    suspend fun captureEnded(seq: Long, readRetained: Boolean?, captureId: UUID?) = locked(Unit) {
        if (recognitionInFlight == seq) recognitionInFlight = NO_HANDOVER_SEQ
        val retained = readRetained ?: (binding == seq)
        if (retained) {
            if (binding == seq) {
                binding = NO_HANDOVER_SEQ
                bindingCaptureIdForStop = null
            }
            bargeIn()?.releaseHandedOverHold(captureId)
        }
    }

    /** THE UNCLAIMED SETTLEMENT: only the claim THIS engine recorded is released; a refusal
     *  never recorded a token, so it cannot overwrite one here. */
    suspend fun unclaimedSettlement(tokenId: Long, captureId: UUID?) = locked(Unit) {
        if (claimedTokenId == tokenId) {
            claimedTokenId = NO_CLAIM_TOKEN
            bargeIn()?.releaseUnclaimedHandover(captureId)
        }
    }

    /** Whether the binding named [seq] — answered under the mutex, so this read is a decision
     *  like every other and can never race a pending verdict or give-back. */
    suspend fun isRetained(seq: Long): Boolean = locked(false) { binding == seq }

    /** THE CLOUD CLAIM: decided under the mutex in order. True when the binding named this
     *  capture AND the sink held a waiting handover for it. A stop() that already decided
     *  refuses: no claim can outlive the session. */
    suspend fun claim(seq: Long, tokenId: Long, captureId: UUID?): Boolean = locked(false) {
        val accepted = binding == seq && bargeIn()?.claimHandedOverHold(captureId) == true
        if (accepted) claimedTokenId = tokenId
        accepted
    }

    /** THE LAST-RESORT STOP RELEASE: whatever is still bound releases, named by ITS OWN capture
     *  id when the owner knows one — never the release-everything form, so a LATER session's
     *  hold is not this stop's to free. The sink owner-checks the id. Every later decision is
     *  refused: no decision can follow a stop. */
    suspend fun stop(recognizingCaptureId: UUID?) = locked(Unit) {
        stopped = true
        if (binding != NO_HANDOVER_SEQ) {
            bargeIn()?.releaseHandedOverHold(bindingCaptureIdForStop ?: recognizingCaptureId)
        }
        binding = NO_HANDOVER_SEQ
        bindingCaptureIdForStop = null
        superseded = NO_HANDOVER_SEQ
        droppedPending = NO_HANDOVER_SEQ
        claimedTokenId = NO_CLAIM_TOKEN
    }

    private suspend fun releaseAtOnce() {
        binding = NO_HANDOVER_SEQ
        bindingCaptureIdForStop = null
        bargeIn()?.releaseHandedOverHold(null)
    }
}
