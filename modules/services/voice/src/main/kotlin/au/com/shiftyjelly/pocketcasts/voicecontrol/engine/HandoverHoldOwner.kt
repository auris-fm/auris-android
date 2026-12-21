package au.com.shiftyjelly.pocketcasts.voicecontrol.engine

import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.CloudAnswerBargeIn

/** Sequence marker for "no capture" in the handover state. */
internal const val NO_HANDOVER_SEQ: Long = -1L

/** Invocation-token id for "no claim recorded". */
internal const val NO_CLAIM_TOKEN: Long = -1L

/**
 * THE ONE HOLD OWNER (voice-intents.md, "A barge-in takes over the hold"): every handover-hold
 * decision — onset-verdict apply, busy-drop, capture end, cloud claim, unclaimed settlement,
 * stop — runs inside ONE fair mutex, so the decisions happen strictly one at a time, in the
 * order the callers' facts arrived. Nothing outside touches the hold state, so no two threads
 * can race over it and no decision needs a compare-and-set re-check.
 *
 * This replaces the per-thread CAS design whose superseded slot, dropped-pending slot and
 * in-flight tracker each needed a re-check patch every review round. The state below is plain
 * (no atomics) because the mutex makes every access exclusive.
 *
 * A fair mutex rather than a dedicated consumer coroutine: the decisions run on the callers'
 * own coroutines (pipeline, onset jobs, recognition jobs), so nothing is left running when the
 * engine's scope is a virtual-time test scope, and a decision made from a cancelled cleanup
 * path still completes (the non-cancellable wrapper on the fire-and-forget events).
 */
internal class HandoverHoldOwner(
    private val bargeIn: () -> CloudAnswerBargeIn?,
) {
    private sealed interface Event {
        /** This capture's onset verdict took the hold: the binding moves to it — unless the
         *  capture was busy-dropped while the verdict flew, then the give-back rules apply. */
        data class VerdictApplied(val seq: Long) : Event

        /** This capture was busy-dropped. It never reaches an end that could release, so if it
         *  holds the binding the hold goes back (to the displaced capture still recognising, or
         *  released at once); if its verdict is still in flight, the apply learns it here. */
        data class BusyDropped(val seq: Long, val verdictPending: Boolean) : Event

        /** The recognition for this capture started: it is the one in flight. */
        data class RecognitionStarted(val seq: Long) : Event

        /** The capture ended (transcribed or VAD-rejected). A capture that READ as retained —
         *  the binding named it when its recognition started — releases at its end under its
         *  capture id, even if a later onset superseded the binding meanwhile (the sink
         *  owner-checks claims). A capture that never read as retained releases nothing. */
        data class CaptureEnded(val seq: Long, val readRetained: Boolean, val captureId: UUID?) : Event

        /** An invocation settled without a registration adopting its claim: release the
         *  un-adopted claim, but only the one this engine recorded. */
        data class UnclaimedSettlement(val tokenId: Long, val captureId: UUID?) : Event

        /** The engine stopped: whatever is still bound releases (the last-resort stop form). */
        data object Stop : Event
    }

    /** Fair: decisions are granted in first-come, first-served order. */
    private val mutex = Mutex()

    /** Set once stop() decided; every later decision is refused. */
    private var stopped = false

    // THE OWNER'S STATE — plain fields, mutex-exclusive access only.
    private var binding: Long = NO_HANDOVER_SEQ
    private var superseded: Long = NO_HANDOVER_SEQ
    private var droppedPending: Long = NO_HANDOVER_SEQ
    private var recognitionInFlight: Long = NO_HANDOVER_SEQ
    private var claimedTokenId: Long = NO_CLAIM_TOKEN

    private suspend fun decide(event: Event) = withContext(NonCancellable) {
        mutex.withLock {
            if (stopped) return@withLock
            when (event) {
                is Event.VerdictApplied -> {
                    if (droppedPending == event.seq) {
                        // THE TAKEOVER NEVER APPLIED at drop time: the binding is unchanged since
                        // the drop — still the displaced capture's (or empty). A stale seq left by
                        // an EARLIER handover is not a fact about THIS hold: a named capture keeps
                        // the hold (its end releases); empty, it releases at once.
                        droppedPending = NO_HANDOVER_SEQ
                        if (binding == NO_HANDOVER_SEQ) releaseAtOnce()
                    } else {
                        superseded = binding
                        binding = event.seq
                    }
                }

                is Event.BusyDropped -> {
                    if (binding == event.seq) {
                        // GIVE THE HOLD BACK: the displaced capture keeps it only if it is still
                        // recognising — its end decision will then release. A displaced capture
                        // that already ended cannot hold it, so release at once. Under the mutex
                        // both facts are seen in arrival order, so no re-check is needed.
                        val previous = superseded
                        superseded = NO_HANDOVER_SEQ
                        binding = NO_HANDOVER_SEQ
                        if (previous != NO_HANDOVER_SEQ && previous == recognitionInFlight) {
                            binding = previous
                        } else {
                            releaseAtOnce()
                        }
                    } else if (event.verdictPending) {
                        droppedPending = event.seq
                    }
                }

                is Event.RecognitionStarted -> {
                    recognitionInFlight = event.seq
                }

                is Event.CaptureEnded -> {
                    if (recognitionInFlight == event.seq) recognitionInFlight = NO_HANDOVER_SEQ
                    if (event.readRetained) {
                        if (binding == event.seq) binding = NO_HANDOVER_SEQ
                        bargeIn()?.releaseHandedOverHold(event.captureId)
                    }
                }

                is Event.UnclaimedSettlement -> {
                    // Only the claim THIS engine recorded is released; a refusal never recorded
                    // a token, so it cannot overwrite one here.
                    if (claimedTokenId == event.tokenId) {
                        claimedTokenId = NO_CLAIM_TOKEN
                        bargeIn()?.releaseUnclaimedHandover(event.captureId)
                    }
                }

                is Event.Stop -> {
                    stopped = true
                    binding = NO_HANDOVER_SEQ
                    superseded = NO_HANDOVER_SEQ
                    droppedPending = NO_HANDOVER_SEQ
                    claimedTokenId = NO_CLAIM_TOKEN
                    bargeIn()?.releaseHandedOverHold(null)
                }
            }
        }
    }

    private suspend fun releaseAtOnce() {
        binding = NO_HANDOVER_SEQ
        bargeIn()?.releaseHandedOverHold(null)
    }

    // ---- Decisions: each runs under the mutex, in the order its caller arrived. ----

    suspend fun verdictApplied(seq: Long) = decide(Event.VerdictApplied(seq))

    suspend fun busyDropped(seq: Long, verdictPending: Boolean) = decide(Event.BusyDropped(seq, verdictPending))

    suspend fun recognitionStarted(seq: Long) = decide(Event.RecognitionStarted(seq))

    suspend fun captureEnded(seq: Long, readRetained: Boolean, captureId: UUID?) =
        decide(Event.CaptureEnded(seq, readRetained, captureId))

    suspend fun unclaimedSettlement(tokenId: Long, captureId: UUID?) =
        decide(Event.UnclaimedSettlement(tokenId, captureId))

    /** A capture that ends WITHOUT a recognition (VAD rejection): the read-time fact is the
     *  binding AT THIS DECISION, computed under the same lock as the end itself so no other
     *  decision can slip between the read and the end. */
    suspend fun captureEndedRetainedNow(seq: Long, captureId: UUID?) = withContext(NonCancellable) {
        mutex.withLock {
            if (stopped) return@withLock
            if (recognitionInFlight == seq) recognitionInFlight = NO_HANDOVER_SEQ
            val retained = binding == seq
            if (retained) {
                binding = NO_HANDOVER_SEQ
                bargeIn()?.releaseHandedOverHold(captureId)
            }
        }
    }

    /** Whether the binding named [seq] — answered under the mutex, so this read is a decision
     *  like every other and can never race a pending verdict or give-back. */
    suspend fun isRetained(seq: Long): Boolean = withContext(NonCancellable) {
        mutex.withLock {
            if (stopped) false else binding == seq
        }
    }

    /** THE CLOUD CLAIM: decided under the mutex in order. True when the binding named this
     *  capture AND the sink held a waiting handover for it. A stop() that already decided
     *  refuses: no claim can outlive the session. */
    suspend fun claim(seq: Long, tokenId: Long, captureId: UUID?): Boolean = withContext(NonCancellable) {
        mutex.withLock {
            if (stopped) {
                false
            } else {
                val accepted = binding == seq && bargeIn()?.claimHandedOverHold(captureId) == true
                if (accepted) claimedTokenId = tokenId
                accepted
            }
        }
    }

    /** THE LAST-RESORT STOP RELEASE: whatever is still bound releases; every later decision is
     *  refused, so no decision can follow a stop. */
    suspend fun stop() = decide(Event.Stop)
}
