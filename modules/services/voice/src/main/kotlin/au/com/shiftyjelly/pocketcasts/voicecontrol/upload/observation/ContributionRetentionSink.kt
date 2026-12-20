package au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation

import java.util.ArrayDeque
import java.util.UUID
import timber.log.Timber

/**
 * Why collection authority was lost. The three loss categories are DISTINCT by construction:
 * [FullRevocation] purges ALL collection PCM immediately; [ListeningClosure] discards only the
 * CURRENT partial and never resumes capture to complete an example; [Deferral] retains ready
 * entries untouched (a scheduling signal, not a deletion).
 */
sealed interface LossReason {
    val cause: String

    /** Withdrawal, policy-disable, lease expiry or account change: purge everything. */
    data class FullRevocation(override val cause: String) : LossReason

    /** Listening/permission closure: current partial dies, completed contributions survive. */
    data class ListeningClosure(override val cause: String) : LossReason

    /** Network loss or budget deferral: nothing is deleted; ready entries wait. */
    data class Deferral(override val cause: String) : LossReason
}

/** One terminal outcome of a capture, joined BY THE FROZEN CAPTURE ID — never guessed. */
sealed interface CollectionOutcome {
    val captureId: UUID

    /** Ordinary pipeline kept no contribution for this capture (bleed/drop/wake-only/no text). */
    // [measuredLanguage] is the language the backend reported on THIS result, when it reported one.
    // It is an INDEPENDENT measured fact: it survives results whose text is unusable (blank or
    // non-content), and it is never inferred from the reason or synthesized (reviewer 1f7fe074).
    data class NotCollected(
        override val captureId: UUID,
        val reason: String,
        val measuredLanguage: String? = null,
        /**
         * The text ASR actually produced when the reason is a PIPELINE decision rather than an
         * absence. A `non_content` result was recognized ("...") and then discarded as a command;
         * its stage observation is completed with that text, never `empty_result`, because the wire
         * contract reserves `empty_result` for recognition that produced no non-whitespace text at
         * all (reviewer cad3379e). Null means the backend produced nothing to carry.
         */
        val observedText: String? = null,
    ) : CollectionOutcome

    /**
     * P1 (reviewer 0cd7e39d): the ASR PROVIDER FAILED for this capture — a known failure,
     * joined at the actual transcribe call. Cancellation is NEVER joined here (it is rethrown,
     * not laundered into a provider fact). Publishable terminal: nothing further can arrive.
     */
    data class AsrFailed(override val captureId: UUID) : CollectionOutcome

    /**
     * P1 (reviewer be375ea1): ASR invocation was CANCELLED — the known cancelled fact is
     * recorded BEFORE rethrowing, WITHOUT early publication. NONTERMINAL: the observation
     * stream stays open; the bounded wait still owns finalization.
     */
    data class AsrCancelled(override val captureId: UUID) : CollectionOutcome

    /**
     * P1 (reviewer be375ea1): the router RAN and reported NO usable intent — the recognizer's
     * OWN reported decision (e.g. no_candidates / low_confidence / validation_failed) travels,
     * never a blanket mapping of every null intent. NONTERMINAL: a later cloud escalation can
     * still supply its normal outcome; the stream is not closed.
     */
    data class RoutingNone(override val captureId: UUID, val recognizerReason: String?) : CollectionOutcome

    /**
     * The router was attempted and could not be used at all — it never ran, so nothing was routed.
     *
     * Distinct from [RoutingNone], which is a router that ran and reported no usable intent: this
     * one means the capability was missing or broken, which is a fault rather than a non-match.
     * NONTERMINAL for the same reason: a later cloud escalation can still supply an outcome.
     */
    data class RoutingFailed(override val captureId: UUID, val reason: String) : CollectionOutcome

    /** ASR produced a transcript for this capture; language is the ACTUAL detected value or null. */
    data class Recognized(
        override val captureId: UUID,
        val transcript: String,
        val detectedLanguage: String?,
    ) : CollectionOutcome

    /**
     * Routing finished with an allowlisted category; unauthorized fields are excluded.
     *
     * A null [intentCategory] means the intent's schema name is not defined, so the record states
     * that routing happened and names nothing -- never an invented action.
     */
    data class Routed(
        override val captureId: UUID,
        val intentCategory: String?,
        val authorizedArgumentFields: Map<String, String>,
    ) : CollectionOutcome

    /**
     * Execution RESULT OBSERVED at the dispatch seam. This is NOT a success label and must never
     * become training ground truth on its own (spec: machine prediction, execution result and
     * explicit user correction are separate); until real execution evidence exists, consumers
     * must treat it as UNVERIFIED.
     */
    data class Executed(
        override val captureId: UUID,
        val dispatchedWithoutThrowing: Boolean,
    ) : CollectionOutcome
}

/** Retained candidate: owns a bounded PCM prefix and later stage outcomes joined by capture id. */
class RetainedCandidate internal constructor(
    val context: CaptureContext,
    /**
     * The allowance metadata bound FROZEN at admission: copied from THIS capture's own admission
     * token/prefix under the same lock that transfers prefix ownership. NULL = never
     * allowance-admitted (or no-prefix completion): publication refuses fail-closed - missing
     * metadata authority never means unconstrained (the frozen-metadata-binding rule).
     */
    val allowanceMetadataCap: Int? = null,
) {
    var pcm: ShortArray? = null
    var sampleRateHz: Int = 16000
    /** The frozen speech-onset index within [pcm] (see [SealedCapture.speechOnsetSample]). */
    var speechOnsetSample: Int = 0
    /** The selected capture input changed while this segment was spoken (see noteCaptureInputChanged). */
    var routeInputChanged: Boolean = false
    var wakeState: SegmentObservation.WakeState = SegmentObservation.WakeState.NotDetected
    var wakeMeasurement: SegmentObservation.WakeMeasurement? = null
    var outcome: CollectionOutcome? = null

    /**
     * P1 (reviewer 0cd7e39d): model identity of the backend ACTUALLY INVOKED for ASR — frozen
     * at the transcribe call from that backend's verified loaded identity, INDEPENDENT of the
     * call's result (a failed/empty invocation still carries it). Null = ASR was never invoked
     * for this capture; the record then claims NO asr model. Never read from the SpeechStarted
     * selection: a backend replacement between selection and invocation must not misattribute.
     */
    var asrInvocationModel: au.com.shiftyjelly.pocketcasts.voicecontrol.upload.model.ModelRef? = null

    /**
     * P1: identity of the router ACTUALLY INVOKED for this capture, frozen when routing runs.
     * Null = routing never ran; the record claims NO router model (loading alone is not routing).
     */
    var routerInvocationModel: au.com.shiftyjelly.pocketcasts.voicecontrol.upload.model.ModelRef? = null

    /**
     * EVERY joined outcome in join order (reviewer 54635caa): stage provenance reads the
     * Recognized/Routed joins from THIS history, not from [outcome], which the terminal
     * Executed join overwrites. Terminal joins are still refused after Executed/NotCollected.
     */
    val stageOutcomes = mutableListOf<CollectionOutcome>()

    /** The ACTUAL translation observed for this capture (null = none ran / not observed). */
    var translation: TranslationProvenance? = null

    /**
     * The ACTUAL execution result the executor reported for this capture's dispatch
     * (null = the executor never reported one; never invented).
     */
    var executionOutcome: ExecutionOutcome? = null

    /**
     * BATCH B SEAL STATE, independent of any single observation (reviewer 399cb2e6 #2): set
     * EXACTLY ONCE under the sink lock, by the outcome-wait deadline ([sealExpiredOutcome]).
     * Recognized/Routed joins and wake-only/empty terminals do NOT seal and do NOT cancel the
     * bounded wait; only actual sealing (this flag) or retention end does.
     */
    var sealed: Boolean = false
        internal set
    var incrementalSamplesAccounted: Long = 0L
    var bytesCharged: Long = 0L
}

/**
 * Retention owner between the observer and the future ContributionStore. Incremental deltas
 * APPEND REAL SAMPLES into a bounded prefix under PER-CLIP cap control (spec cut 3: the
 * aggregate CollectionBudget ledger is gone — memory is bounded by the per-recording byte cap
 * and a fixed [MAX_PENDING_FINALIZATION] count of recordings waiting for finalization).
 * The three loss categories stay distinct: revocation purges all charges; listening closure ends
 * only the open prefix; deferral changes nothing.
 */
open class ContributionRetentionSink(
    private val maxBytesPerClip: Long = SegmentObserver.DEFAULT_MAX_RETAINED_BYTES,
    /** Injectable monotonic clock (Batch B): the outcome-wait deadline is frozen at REAL
     *  completion time in THIS clock domain, so delayed registration cannot extend the wait. */
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    /** Observes each content-free loss decision (cause name only). Production wires a
     * log line; tests capture events. The sink itself keeps NO history: a long-lived
     * singleton appending every discard grew without bound. */
    private val lossEventObserver: ((event: String, runningCount: Int) -> Unit)? = null,
) : SegmentSink,
    RevocationAware {

    /** Invoked when the sink ends retention for a capture (budget/cap refusal), post-terminal. */
    var onRetentionEnded: ((CaptureContext) -> Unit)? = null

    /**
     * BATCH B hooks for the bounded outcome finalizer. Each fires OUTSIDE the sink lock, exactly
     * once per event, ONLY while attached (null otherwise — behavior unchanged).
     *  - [onCandidateRetained]: (captureId, purgeGeneration at retain) — the finalizer arms the
     *    capture's finite deadline and re-validates liveness against that generation, so a
     *    callback that straddles a purge cannot resurrect a timer for a purged capture.
     *  - [onCaptureReleased]: retention ENDED for the capture (release, evict, revoke) — the
     *    ONLY non-purge timer cancellation.
     *  - [onPurged]: full revocation cancelled everything — all timers drop.
     * NONTERMINAL joins (Recognized/Routed) and non-publishable terminal joins (wake-only,
     * empty) fire NO hook: the bounded wait continues for unresolved required observations
     * (reviewer 399cb2e6 #2).
     */
    var onCandidateRetained: ((UUID, Long, Long) -> Unit)? = null
    var onCaptureReleased: ((UUID) -> Unit)? = null
    var onCaptureSealed: ((UUID) -> Unit)? = null
    var onPurged: (() -> Unit)? = null

    /**
     * THE GUARDED PUBLISH HOOK (task73): invoked ONCE outside the sink lock when a retained
     * capture records its TERMINAL Executed outcome with retained PCM. The engine's execution
     * join is the only signal that reaches publication; Routed/Recognized-only captures never
     * fire it. The receiver owns the candidate snapshot (re-reads [RetainedCandidate.pcm],
     * finishes with [releaseRetained]); invocations are dispatched, never run under `lock`.
     */
    var onReadyForPublication: ((SealedCapture) -> Unit)? = null

    private val lock = Any()

    /** BATCH B: increments on every full revocation; deadline registration is generation-checked. */
    private var purgeGeneration: Long = 0L
    private var openPrefix: OpenPrefix? = null
    private val candidates = ArrayDeque<RetainedCandidate>()

    private class OpenPrefix(val context: CaptureContext, val buffer: MutableList<ShortArray>) {
        /** Frozen at admission; travels with THIS capture only (reviewer be120bf2 #2). */
        var allowanceMetadataCap: Int? = null
        var chargedBytes: Long = 0L

        /** Valid length per ADOPTED array (arrays may carry unused reserved capacity at the tail;
         * readers must slice to this length — reviewer 79b2b5c9 b1/b3: one array, FULL-CAPACITY
         * charge until dropped, valid range separate from size). */
        val validLengths = java.util.IdentityHashMap<ShortArray, Int>()

        fun samples(): Long = buffer.sumOf { (validLengths[it] ?: it.size).toLong() }
    }

    /** Content-free loss-decision counts, by cause name (never audio/text). Bounded: one
     * entry per DISTINCT cause, not per event — the audit trail itself is the injected
     * observer's job. */
    val lossReasonCounts: Map<String, Int> get() = synchronized(lock) { lossReasonCountsInternal.toMap() }
    private val lossReasonCountsInternal = mutableMapOf<String, Int>()

    /**
     * Opens a bounded prefix ONLY when the first-chunk reservation succeeds; a refused budget
     * means zero PCM allocated for this capture.
     */
    // Opens the owned prefix. The reviewer requires RESERVE ACTUAL BYTES BEFORE ALLOCATION:
    // the charge here is exactly the first chunk's bytes, and the caller hands that array over
    // to the sink (adopted, no copy) — so the reserved amount equals the allocated amount.
    override fun started(observation: SegmentObservation.Started): Boolean {
        val actualBytes = observation.firstChunk.size.toLong() * BYTES_PER_SAMPLE
        if (actualBytes > maxBytesPerClip) return false
        synchronized(lock) {
            // ADOPT the production array: ownership transfers, zero extra allocation.
            openPrefix = OpenPrefix(observation.context, mutableListOf(observation.firstChunk)).apply {
                chargedBytes = actualBytes
                validLengths[observation.firstChunk] = observation.firstChunk.size
                allowanceMetadataCap = observation.allowanceMetadataCapBytes
            }
        }
        return true
    }

    /** ADMIT reserves exact producer bytes BEFORE any native copy-out; refusal allocates nothing. */
    override fun admit(observation: SegmentObservation.Admission): ReservationToken? {
        val bytes = observation.producerSamples.toLong() * BYTES_PER_SAMPLE
        // Empty prefix (size 0): still admitted — nothing allocated, nothing charged; the
        // capture retains from deltas onward under the same ownership.
        if (bytes > maxBytesPerClip) return null
        // The frozen cap rides on the ADMISSION TOKEN itself (capture-owned): it reaches the
        // prefix at adoption inside the ownership-transfer lock, never a shared scalar.
        // A FAILED admission creates no token, so no cap survives a refusal.
        val token = ReservationToken(observation.context.captureId, nextReservationId(), bytes, observation.allowanceMetadataCapBytes)
        synchronized(lock) {
            tokens[token.id] = token
            leases.getOrPut(token.captureId) { mutableListOf() }.add(ReservationLease(token.id, bytes))
        }
        return token
    }

    /** Completes an admitted start: THIS token's used range transfers in with NO new charge. */
    override fun hasOpenPrefix(context: CaptureContext): Boolean = synchronized(lock) {
        openPrefix?.context == context
    }

    override fun adopted(observation: SegmentObservation.Started, token: ReservationToken?): Boolean {
        if (token == null) return false
        val capacityBytes = observation.firstChunk.size.toLong() * BYTES_PER_SAMPLE
        // Reviewer 79b2b5c9 b1: the sink adopts the WHOLE ARRAY, so its full CAPACITY stays
        // charged while it is live — releasing "unused" bytes here would under-account memory the
        // prefix still pins. Valid audio = observation.validSamples (b3), stored separately.
        // Growth beyond the admitted reservation must be charged to close the gap; refusal ends
        // retention explicitly rather than exceed the cap.
        if (capacityBytes > maxBytesPerClip) {
            endPrefixWithTerminal(OpenPrefix(observation.context, mutableListOf()).apply { chargedBytes = token.bytes }, "adoption-over-cap")
            dropTokenLocked(token)
            return false
        }
        token.bytes = capacityBytes
        val validBytes = observation.validSamples.toLong() * BYTES_PER_SAMPLE
        synchronized(lock) {
            // Transfer ownership atomically: the token's FULL-CAPACITY charge moves into the
            // prefix; its lease disappears so no later release can double-return it.
            dropLeaseLocked(token.captureId, token.id)
            tokens.remove(token.id)
            openPrefix = OpenPrefix(observation.context, mutableListOf(observation.firstChunk)).apply {
                chargedBytes = token.bytes
                validLengths[observation.firstChunk] = observation.validSamples
                // Capture-OWNED: copied from this capture's own admission token inside the SAME
                // synchronized block that transfers prefix ownership - no shared scalar, no
                // cross-capture read (reviewer be120bf2 #2).
                allowanceMetadataCap = token.allowanceMetadataCapBytes
            }
            // The drained-valid shortfall vs capacity remains charged WITH the array; when the
            // capture completes or purges, release uses chargedBytes (capacity), never valid audio.
            check(validBytes <= token.bytes) { "valid range exceeds charged capacity" }
        }
        return true
    }

    private fun dropTokenLocked(token: ReservationToken) {
        synchronized(lock) {
            token.bytes = 0L
            dropLeaseLocked(token.captureId, token.id)
            tokens.remove(token.id)
        }
    }

    /** Producer-drop path for an initial allocation that never transferred. */
    override fun releaseInitial(context: CaptureContext, token: ReservationToken?) {
        if (token == null) return
        synchronized(lock) {
            val live = tokens[token.id] ?: return
            live.bytes = 0L
            dropLeaseLocked(live.captureId, live.id)
            tokens.remove(live.id)
        }
    }

    /** Appends REAL samples: reserve the delta BEFORE any copy; enforce per-clip + aggregate caps. */
    override fun incremental(observation: SegmentObservation.Incremental, samples: ShortArray) {
        if (samples.isEmpty()) return
        val needed = samples.size.toLong() * BYTES_PER_SAMPLE
        val prefix = synchronized(lock) { openPrefix?.takeIf { it.context == observation.context } } ?: return
        var ended = false
        synchronized(lock) {
            val still = openPrefix?.takeIf { it.context == observation.context } ?: return
            if (still.chargedBytes + needed > maxBytesPerClip) {
                ended = true
            } else {
                // Owned chunk: a bounded COPY under reservation (the caller's array stays theirs).
                still.buffer.add(samples.copyOf())
                still.chargedBytes += needed
            }
        }
        if (ended) endPrefixWithTerminal(prefix, "retention-cap")
    }

    // --- Reserve-before-copy delta protocol (blocker b3): reservation charges the budget but
    // allocates NOTHING; commit transfers the caller's drained array under the SAME charge;
    // release returns the charge when the copy-out failed. Growth beyond the per-clip cap ends
    // THIS capture with exactly one terminal and releases everything it owned. ---

    /**
     * Outstanding reservation leases (the lease charge rule): each lease is the budget charge for
     * an array the PRODUCER currently holds between reserve and commit/release. A revocation may
     * MARK a lease cancelled, but MUST NOT release its charge while the producer still holds the
     * allocated array — inflight live bytes stay charged until the producer's finally-path calls
     * releaseLease()/commit transfer ownership. Finished buffers purge immediately; leases do not.
     */
    private val leases = mutableMapOf<UUID, MutableList<ReservationLease>>()

    /** Total bytes still covered by outstanding (producer-held) leases for a capture. */
    private fun outstandingFor(captureId: UUID): Long = leases[captureId]?.sumOf { it.bytes } ?: 0L

    private class ReservationLease(val tokenId: Long, val bytes: Long, var cancelled: Boolean = false)

    /** Live reservation tokens by id (per-allocation; reviewer 23cae70e b3). */
    private val tokens = mutableMapOf<Long, ReservationToken>()
    private var reservationSeq = 0L
    private fun nextReservationId(): Long = synchronized(lock) { ++reservationSeq }

    override fun reserveDelta(context: CaptureContext, samples: Int): ReservationToken? {
        val bytes = samples.toLong() * BYTES_PER_SAMPLE
        val prefix = synchronized(lock) { openPrefix?.takeIf { it.context == context } } ?: return null
        // Per-clip cap accounts for THIS capture's outstanding allocations only (no global
        // pendingDeltaBytes assumption — reviewer 23cae70e b3).
        if (prefix.chargedBytes + outstandingFor(context.captureId) + bytes > maxBytesPerClip) return null
        val token = ReservationToken(context.captureId, nextReservationId(), bytes)
        synchronized(lock) {
            tokens[token.id] = token
            leases.getOrPut(context.captureId) { mutableListOf() }.add(ReservationLease(token.id, bytes))
        }
        return token
    }

    /** Returns true when the delta was adopted; false when refused (revoked or unknown token). */
    override fun commitDelta(context: CaptureContext, drained: ShortArray, copied: Int, token: ReservationToken?): Boolean {
        if (token == null || token.captureId != context.captureId) return false
        return synchronized(lock) {
            // Token validity FIRST: an already-consumed/released token commits NOTHING.
            val live = tokens[token.id] ?: return@synchronized false
            // Stale-commit guard: a lease marked cancelled by revocation may NOT transfer into
            // retained ownership. The producer still holds the array; its charge leaves ONLY via
            // releaseDelta when the producer drops it (the lease charge rule).
            val cancelled = leases[context.captureId]?.any { it.tokenId == token.id && it.cancelled } == true
            val prefix = openPrefix?.takeIf { it.context == context && !cancelled } ?: return@synchronized false
            // VALIDATE FIRST (reviewer b81c61df b2): the valid range must fit the array, and the
            // WHOLE capacity charge (token's own + any growth gap) must be secured BEFORE the
            // prefix is mutated. On refusal NOTHING is appended — the producer still owns the
            // array and its token charge leaves only via releaseDelta.
            if (copied < 0 || copied > drained.size) return@synchronized false
            val capacityBytes = drained.size.toLong() * BYTES_PER_SAMPLE
            // (No aggregate ledger since the CollectionBudget cut: capacity above is bounded by
            // the per-clip cap check below and by reserveDelta's outstanding accounting.)
            // Per-clip aggregate cap: prefix total after transfer must stay within the cap.
            if (prefix.chargedBytes + capacityBytes > maxBytesPerClip) {
                endPrefixWithTerminal(prefix, "retention-cap")
                return@synchronized false
            }
            // ADOPT the ORIGINAL array and its valid range — no second array, ONE charge for the
            // WHOLE capacity: the array stays fully charged while live;
            // "unused" tail bytes are pinned memory, not free budget. Valid audio length is
            // stored separately so readers never see zero padding.
            prefix.buffer.add(drained)
            prefix.validLengths[drained] = copied
            live.bytes = capacityBytes
            prefix.chargedBytes += live.bytes
            dropLeaseLocked(context.captureId, token.id)
            live.bytes = 0L
            tokens.remove(token.id)
            true
        }
    }

    override fun releaseDelta(context: CaptureContext, token: ReservationToken?) {
        if (token == null || token.captureId != context.captureId) return
        synchronized(lock) {
            // The producer DROPPED the allocated array: now (and only now) may THAT token's
            // remaining charge leave the budget — exactly once, never another capture's bytes.
            val live = tokens[token.id] ?: return@synchronized
            live.bytes = 0L
            dropLeaseLocked(context.captureId, token.id)
            tokens.remove(token.id)
        }
    }

    private fun dropLeaseLocked(captureId: java.util.UUID, tokenId: Long) {
        val list = leases[captureId] ?: return
        list.removeAll { it.tokenId == tokenId }
        if (list.isEmpty()) leases.remove(captureId)
    }

    /** Revocation marks OUTSTANDING leases cancelled; charges release on producer drop only. */
    fun markLeasesCancelled(captureId: java.util.UUID): Int = synchronized(lock) {
        val list = leases[captureId] ?: return@synchronized 0
        list.forEach { it.cancelled = true }
        list.size
    }

    /** Bytes still charged to producer-held arrays (inflight live audio, not yet dropped). */
    fun outstandingLeaseBytesForTest(): Long = synchronized(lock) { leases.values.sumOf { l -> l.sumOf { it.bytes } } }

    // Completion handoff with PEAK accounting (reviewer b81c61df b1): the FULL flattened output
    // is reserved while every prefix array is still live, so the budget carries both allocations
    // during flattening; the retired prefix charge releases exactly once after transfer. A
    // refused completion CANCELS the capture — the retained prefix releases completely and a
    // terminal is recorded; nothing stays pinned as an open, uncharged buffer. Per-clip cap
    // applies to both paths.
    override fun completed(observation: SegmentObservation.Completed): Boolean {
        val fullSamples = observation.frames.sumOf { it.size }
        val fullBytes = fullSamples.toLong() * BYTES_PER_SAMPLE
        // The frozen cap copied from THIS capture's prefix under the ownership-transfer lock
        // (written only inside that synchronized block; see the transfer branch below).
        var completionCap: Int? = null
        if (fullBytes > maxBytesPerClip) {
            logLoss("refused-handoff:clip-cap")
            // Refusal must not leave the capture retained-open: cancel/release the prefix too.
            synchronized(lock) { openPrefix?.takeIf { it.context == observation.context } }?.let { endPrefixWithTerminal(it, "completion-refused:clip-cap") }
            return false
        }
        // FIXED PENDING COUNT replaces the aggregate ledger (spec cut 3): memory is bounded by
        // the per-clip cap on EACH recording plus a fixed number of recordings allowed to wait
        // for finalization at once. Beyond the cap the capture is refused, not queued.
        if (synchronized(lock) { candidates.size } >= MAX_PENDING_FINALIZATION) {
            logLoss("refused-handoff:pending-cap")
            synchronized(lock) { openPrefix?.takeIf { it.context == observation.context } }?.let { endPrefixWithTerminal(it, "completion-refused:pending-cap") }
            return false
        }
        val prefix = synchronized(lock) { openPrefix?.takeIf { it.context == observation.context } }
        if (prefix != null) {
            val owned = flattenOwned(observation.frames, fullSamples)
            val transferred = synchronized(lock) {
                if (openPrefix === prefix) {
                    prefix.buffer.clear()
                    prefix.validLengths.clear()
                    prefix.chargedBytes = fullBytes
                    openPrefix = null
                    // Copy THIS capture's frozen cap inside the SAME lock that ends prefix
                    // ownership (reviewer be120bf2 #2).
                    completionCap = prefix.allowanceMetadataCap
                    true
                } else {
                    false
                }
            }
            if (!transferred) {
                completionCap = null
                // Prefix was closed concurrently (revoke/cancel already handled it); retain nothing.
                return false
            }
            val completedAtMs = nowMs() // REAL completion time: frozen under this lock
            val candidate = RetainedCandidate(
                observation.context,
                allowanceMetadataCap = completionCap,
            ).apply {
                // The pending mid-speech fact becomes this candidate's own flag, so retention
                // no longer depends on the set entry staying around.
                if (midSpeechInputChanges.remove(observation.context.captureId)) routeInputChanged = true
                pcm = owned
                sampleRateHz = observation.sampleRateHz
                wakeState = observation.wakeState
                wakeMeasurement = observation.wakeMeasurement
                speechOnsetSample = observation.speechOnsetSample
                bytesCharged = fullBytes
                incrementalSamplesAccounted = fullSamples.toLong()
            }
            val gen: Long
            synchronized(lock) {
                // Copied from THIS capture's own prefix inside the SAME lock that ends prefix
                // ownership - capture-owned, no shared scalar (reviewer be120bf2 #2).
                candidates.addLast(candidate)
                gen = purgeGeneration
            }
            onCandidateRetained?.invoke(candidate.context.captureId, gen, completedAtMs)
            return true
        }
        val owned = flattenOwned(observation.frames, fullSamples)
        // No-prefix completion: NO frozen authority exists for this capture - the candidate
        // carries none and publication refuses fail-closed. No global "current cap" is consulted.
        val candidate = RetainedCandidate(observation.context).apply {
            if (midSpeechInputChanges.remove(observation.context.captureId)) routeInputChanged = true
            pcm = owned
            sampleRateHz = observation.sampleRateHz
            wakeState = observation.wakeState
            wakeMeasurement = observation.wakeMeasurement
            speechOnsetSample = observation.speechOnsetSample
            bytesCharged = fullBytes
        }
        val completedAtMs = nowMs() // REAL completion time: frozen under this lock
        val gen: Long
        synchronized(lock) {
            candidates.addLast(candidate)
            gen = purgeGeneration
        }
        onCandidateRetained?.invoke(candidate.context.captureId, gen, completedAtMs)
        return true
    }

    private fun flattenOwned(frames: List<ShortArray>, total: Int): ShortArray {
        val out = ShortArray(total)
        var offset = 0
        for (f in frames) {
            System.arraycopy(f, 0, out, offset, f.size)
            offset += f.size
        }
        return out
    }

    /** Cancellation releases the open prefix's charge completely — nothing survives it. */
    override fun cancelled(observation: SegmentObservation.Cancelled) {
        val prefix = synchronized(lock) { openPrefix?.takeIf { it.context == observation.context } }
        if (prefix != null) {
            // Producer-held lease bytes stay charged until the producer drops them; everything
            // else in the prefix releases now (the lease charge rule). Lease charges live in
            // pendingDeltaBytes, NOT in prefix.chargedBytes (commit transfers them), so the whole
            // finished-prefix charge is releasable immediately.
            releasePrefix(prefix)
            synchronized(lock) { if (openPrefix === prefix) openPrefix = null }
        }
        logLoss("partial-discard:${observation.reason}")
    }

    /** FULL REVOCATION: every retained byte (prefix + ready) is released immediately. */
    override fun purgeAllForRevocation(reason: String) {
        synchronized(lock) {
            purgeGeneration += 1
            openPrefix?.let { prefix ->
                // Finished-buffer bytes release immediately on revocation; the separate
                // outstanding-lease charge (pendingDeltaBytes) survives until the producer drops.
                releasePrefix(prefix)
                openPrefix = null
            }
            // Finished/retained buffers purge immediately; OUTSTANDING leases stay charged until
            // the producer's finally path releases them (the lease charge rule). Mark them so any
            // later commit is refused as cancelled.
            leases.values.flatten().forEach { it.cancelled = true }
            while (candidates.isNotEmpty()) {
                val c = candidates.pollFirst() ?: break
                c.pcm = null
            }
            // Count INSIDE the purge lock; the observer is invoked AFTER the outer block below —
            // it is a production log write, and the sink lock must not be held while it runs.
            lossReasonCountsInternal.merge("purge-all:$reason", 1, Int::plus)
        }
        // Outside the outer lock: the observer is a log write, and revocation must not hold the
        // sink lock while a file write runs (a nested release inside an outer synchronized does
        // not release the outer lock, so this must not route through logLoss).
        lossEventObserver?.invoke("purge-all:$reason", synchronized(lock) { lossReasonCountsInternal["purge-all:$reason"] ?: 1 })
        // BATCH B: every deadline is moot after a purge (outside the lock).
        onPurged?.invoke()
    }

    /** NETWORK/BUDGET DEFERRAL: retained ready entries stay exactly as they are. */
    fun defer(reason: LossReason.Deferral) = logLoss("defer:${reason.cause}")

    /** Join an outcome by the FROZEN capture id; unknown/evicted ids are refused, never guessed. */
    fun joinOutcome(outcome: CollectionOutcome): Boolean {
        var fired: SealedCapture? = null
        synchronized(lock) {
            val candidate = candidates.find { it.context.captureId == outcome.captureId } ?: return false
            if (candidate.sealed) {
                return false // BATCH B: sealed immutable record — late outcomes REFUSED
            }
            if (candidate.outcome is CollectionOutcome.Executed ||
                candidate.outcome is CollectionOutcome.NotCollected ||
                candidate.outcome is CollectionOutcome.AsrFailed
            ) {
                return false // terminal outcome already recorded
            }
            candidate.outcome = outcome
            candidate.stageOutcomes.add(outcome)
            // TERMINAL BLEED DELIVERY (spec + reviewer 1e4295a1): a bleed rejection is a publishable
            // observation like Executed — the provenance record is the only durable witness that the
            // correlator made a real decision. Other NotCollected reasons stay unpublished: the
            // bounded wait continues (no seal, no hook). Publication still passes every trigger
            // guard (frozen identity, consent, eligibility) unchanged.
            // P1 (reviewer 0cd7e39d): a joined ASR provider failure is a KNOWN terminal fact —
            // publishable like bleed, never left to dry into a wait-expiry unknown.
            val publishable = outcome is CollectionOutcome.Executed ||
                outcome is CollectionOutcome.AsrFailed ||
                (outcome as? CollectionOutcome.NotCollected)?.reason == "bleed"
            if (publishable) {
                // ONE SEAL OPERATION for BOTH completion paths (reviewer be6bb62e #1): early
                // completion seals and snapshots under THIS sink lock BEFORE dispatch, with
                // cause terminal — the deadline later finds sealed and refuses; no async reader
                // can observe the mutable candidate mid-publication.
                candidate.sealed = true
                fired = snapshot(candidate, SealedCapture.CAUSE_TERMINAL)
            }
        }
        // HOOK OUTSIDE THE LOCK (dispatched, never re-entrant): the receiver reads ONLY the
        // immutable snapshot.
        // ACCEPTANCE is independent of publication/sealing (reviewer 6a45f411): every accepted
        // join (nonterminal AND sealing) returns true; only the refusal branches above are false.
        if (fired != null) {
            // BATCH B (reviewer 62023896 #2): actual sealing cancels the capture's timer too.
            onCaptureSealed?.invoke(outcome.captureId)
            if (onReadyForPublication == null) {
                // A seal with NO attached publish trigger means the audio is retained forever with
                // no queue entry and no log — the exact device symptom of a startup path that never
                // reached UploadTrigger.start() (spec 2aea78c3: every silent return gets a line).
                Timber.i(
                    "voice-capture publish: refused capture=%s reason=no-publisher-attached",
                    outcome.captureId,
                )
            }
            onReadyForPublication?.invoke(fired)
        }
        return true
    }

    /**
     * TEST SEAM: the observations this sink has joined for [captureId], as of now. Read by controls
     * that assert on what the engine OBSERVED about a segment without installing the production
     * outcome-wait finalizer. It is a copy taken under the sink lock, never the live candidate.
     */
    internal fun observedForTest(captureId: java.util.UUID): List<CollectionOutcome> = synchronized(lock) {
        candidates.firstOrNull { it.context.captureId == captureId }?.stageOutcomes?.toList() ?: emptyList()
    }

    /** IMMUTABLE publication snapshot, built under the sink lock from the candidate's current
     *  state. The candidate is never dispatched; async publication reads this only. */
    private fun snapshot(candidate: RetainedCandidate, cause: String): SealedCapture = SealedCapture(
        captureId = candidate.context.captureId,
        context = if (candidate.routeInputChanged) candidate.context.copy(routeShareable = false) else candidate.context,
        pcm = candidate.pcm ?: ShortArray(0),
        sampleRateHz = candidate.sampleRateHz,
        wakeState = candidate.wakeState,
        wakeMeasurement = candidate.wakeMeasurement,
        speechOnsetSample = candidate.speechOnsetSample,
        outcome = candidate.outcome,
        stageHistory = candidate.stageOutcomes.toList(),
        translation = candidate.translation,
        asrInvocationModel = candidate.asrInvocationModel,
        routerInvocationModel = candidate.routerInvocationModel,
        executionOutcome = candidate.executionOutcome,
        allowanceMetadataCap = candidate.allowanceMetadataCap,
        cause = cause,
    )

    /**
     * BATCH B EXACTLY-ONCE SEALING, ATOMIC WITH VALIDATION (reviewer be6bb62e #3): the
     * deadline's firing validates generation + presence + not-already-sealed and seals under
     * THIS ONE sink-lock boundary — there is no check-then-fire window for a purge, an early
     * completion, or a racing deadline to slip into. Returns the immutable publication
     * snapshot (cause [SealedCapture.CAUSE_OUTCOME_WAIT_EXPIRED]) which the caller dispatches,
     * or null when: the generation is stale (the capture was revoked between registration and
     * firing — reviewer 399cb2e6 #3), the id is unknown/evicted, already sealed (exactly-once:
     * whichever of timer/terminal sealed first wins), or already carried a publishable
     * terminal (Executed/bleed — its publication already ran at the join).
     *
     * Sealing preserves every known fact: a wake-only/empty NotCollected terminal keeps its
     * reason; only a capture with NO terminal observation records the expired wait as its
     * outcome. Unresolved stages are typed by [EngineStageProvenance] from the snapshot cause.
     */
    fun sealExpiredOutcome(captureId: UUID, atGeneration: Long): SealedCapture? {
        var fired: SealedCapture? = null
        synchronized(lock) {
            if (purgeGeneration != atGeneration) return null // stale registration: revoked meanwhile
            val candidate = candidates.firstOrNull { it.context.captureId == captureId } ?: return null
            if (candidate.sealed) return null // already sealed: exactly-once
            if (candidate.outcome is CollectionOutcome.Executed ||
                candidate.outcome is CollectionOutcome.AsrFailed ||
                (candidate.outcome as? CollectionOutcome.NotCollected)?.reason == "bleed"
            ) {
                return null // publishable terminal sealed first: its publication already ran
            }
            candidate.sealed = true
            if (candidate.outcome == null) {
                candidate.outcome = CollectionOutcome.NotCollected(captureId, SealedCapture.CAUSE_OUTCOME_WAIT_EXPIRED)
            }
            fired = snapshot(candidate, SealedCapture.CAUSE_OUTCOME_WAIT_EXPIRED)
        }
        // HOOK OUTSIDE THE LOCK: the sealed snapshot goes through the REAL publication path.
        if (fired != null) {
            onCaptureSealed?.invoke(captureId)
            if (onReadyForPublication == null) {
                Timber.i(
                    "voice-capture publish: refused capture=%s reason=no-publish-trigger-attached stage=outcome-wait-expired",
                    captureId,
                )
            }
            onReadyForPublication?.invoke(fired)
        }
        return fired
    }

    /** BATCH B: the current purge generation, for timer ownership decisions. */
    fun currentPurgeGeneration(): Long = synchronized(lock) { purgeGeneration }

    /**
     * BATCH B REGISTRATION VALIDATION (reviewer 62023896 #2): a retained callback delivered
     * AFTER an early seal/release in the SAME generation must not arm a timer. True only when
     * the generation still matches AND the capture is present AND unsealed AND did not carry a
     * publishable terminal. The atomic firing check in [sealExpiredOutcome] is unaffected.
     */
    fun canAcceptOutcomeWaitRegistration(captureId: UUID, atGeneration: Long): Boolean = synchronized(lock) {
        if (purgeGeneration != atGeneration) return false
        val candidate = candidates.firstOrNull { it.context.captureId == captureId } ?: return false
        if (candidate.sealed) return false
        !(
            candidate.outcome is CollectionOutcome.Executed ||
                (candidate.outcome as? CollectionOutcome.NotCollected)?.reason == "bleed"
            )
    }

    fun releaseRetained(captureId: UUID): Boolean {
        synchronized(lock) {
            val removed = candidates.firstOrNull { it.context.captureId == captureId } ?: return false
            candidates.remove(removed)
            midSpeechInputChanges.remove(captureId)
            removed.bytesCharged = 0L
            removed.pcm = null
        }
        // Retention ended: the finalizer cancels this capture's deadline.
        onCaptureReleased?.invoke(captureId)
        return true
    }

    fun retainedCount(): Int = synchronized(lock) { candidates.size }

    /**
     * Records the ACTUAL translation provenance observed for a capture.
     * The sink is the owner of retained state, so the observation is stored beside the candidate
     * rather than mutating an already-issued context identity.
     */
    fun noteTranslation(captureId: UUID, provenance: TranslationProvenance): Boolean = synchronized(lock) {
        val candidate = candidates.firstOrNull { it.context.captureId == captureId } ?: return false
        if (candidate.sealed) return false // BATCH B: sealed immutable record
        candidate.translation = provenance
        true
    }

    /**
     * P1 (reviewer 0cd7e39d): freezes the INVOKED backend's verified loaded identity at the
     * actual ASR invocation, independently of the invocation's result. Same ownership rule as
     * [noteTranslation]; refused after sealing. A backend replaced between the SpeechStarted
     * selection and this call cannot misattribute: THIS value is what the record claims.
     */
    /**
     * Flags the OPEN capture whose selected input changed while it was spoken. The publication
     * snapshot then reads the sharing route stage as discarded, whatever the identification said
     * at segment start; a sealed capture is refused like any late observation.
     */
    open fun noteCaptureInputChanged(captureId: UUID): Boolean = synchronized(lock) {
        val candidate = candidates.firstOrNull { it.context.captureId == captureId }
        if (candidate != null) {
            if (candidate.sealed) return false
            candidate.routeInputChanged = true
        } else {
            // The capture is still being collected: no candidate exists until its completion
            // hands the frames over. Remember the fact; the completion's candidate picks it up.
            midSpeechInputChanges += captureId
        }
        true
    }

    /**
     * Captures whose selected input changed mid-speech, before their completion created the
     * candidate. Written by [noteCaptureInputChanged] and consumed exactly once: by the
     * candidate the completion creates, or by the observer's close when the capture ends without
     * one, so it never outlives a capture.
     */
    private val midSpeechInputChanges = mutableSetOf<UUID>()

    /**
     * Drops a capture's pending mid-speech fact. Called by the observer's close, so the set never
     * holds a capture that is no longer open — the only way it could grow without bound.
     */
    internal fun forgetCapture(captureId: UUID): Boolean = synchronized(lock) { midSpeechInputChanges.remove(captureId) }

    /** True when no pending fact is held: after every capture has closed, the set is empty. */
    internal fun hasNoPendingInputChanges(): Boolean = synchronized(lock) { midSpeechInputChanges.isEmpty() }


    open fun noteAsrInvocation(captureId: UUID, ref: au.com.shiftyjelly.pocketcasts.voicecontrol.upload.model.ModelRef): Boolean = synchronized(lock) {
        val candidate = candidates.firstOrNull { it.context.captureId == captureId } ?: return false
        if (candidate.sealed) return false
        candidate.asrInvocationModel = ref
        true
    }

    /**
     * P1: freezes the router identity AT the actual routing invocation. Loading a model is not
     * routing; a record claims the router model only when routing ran with it.
     */
    open fun noteRouterInvocation(captureId: UUID, ref: au.com.shiftyjelly.pocketcasts.voicecontrol.upload.model.ModelRef): Boolean = synchronized(lock) {
        val candidate = candidates.firstOrNull { it.context.captureId == captureId } ?: return false
        if (candidate.sealed) return false
        candidate.routerInvocationModel = ref
        true
    }

    /**
     * Records the ACTUAL execution result reported by the executor for a capture (spec audit).
     * Same ownership rule as [noteTranslation]: the sink owns retained state, so the observation
     * is stored beside the candidate rather than mutating the issued context. Refused for an
     * unknown/evicted capture, and a terminal outcome is NOT overwritten.
     */
    open fun noteExecutionOutcome(captureId: UUID, outcome: ExecutionOutcome): Boolean = synchronized(lock) {
        val candidate = candidates.firstOrNull { it.context.captureId == captureId } ?: return false
        if (candidate.sealed) return false // BATCH B: sealed immutable record
        if (candidate.executionOutcome != null) return false
        candidate.executionOutcome = outcome
        true
    }

    /** Test visibility: retains a candidate directly so outcome recording can be exercised. The
     * frozen allowance cap is EXPLICIT: null (the default) refuses publication fail-closed. */
    open fun retainCandidateForTest(captureId: UUID, allowanceMetadataCap: Int? = null): Boolean {
        val completedAtMs = nowMs()
        val gen: Long
        synchronized(lock) {
            candidates += RetainedCandidate(
                context = CaptureContext(captureId = captureId, captureSession = 1L, routeClass = "Headset", wakeRequired = true),
                allowanceMetadataCap = allowanceMetadataCap,
            )
            gen = purgeGeneration
        }
        onCandidateRetained?.invoke(captureId, gen, completedAtMs)
        return true
    }

    /** Test visibility: the live candidate for a retained capture, WITHOUT copying its PCM. */
    fun retainedCandidateForTest(captureId: UUID): RetainedCandidate? = synchronized(lock) { candidates.firstOrNull { it.context.captureId == captureId } }

    /** Test/diagnostic: total bytes currently charged to this sink across all captures. */
    fun totalChargedBytesForTest(): Long = synchronized(lock) {
        candidates.sumOf { it.bytesCharged } + (openPrefix?.chargedBytes ?: 0L) + tokens.values.sumOf { it.bytes }
    }

    fun retainedSnapshot(): List<RetainedCandidate> = synchronized(lock) { candidates.toList() }

    /**
     * Test seam: the publication snapshot VIEW of a live candidate with the pre-Batch-B
     * (early-completion) cause, for controls that build records from unsealed candidates.
     * Real publication always snapshots under the seal operation; this never dispatches.
     */
    fun sealedSnapshotForTest(captureId: UUID): SealedCapture? = synchronized(lock) {
        candidates.firstOrNull { it.context.captureId == captureId }?.let { snapshot(it, SealedCapture.CAUSE_TERMINAL) }
    }

    /** Charge currently carried by the OPEN prefix for [context] (0 when none/other). */
    fun prefixBytesChargedForTest(context: CaptureContext): Long = synchronized(lock) {
        openPrefix?.takeIf { it.context == context }?.chargedBytes ?: 0L
    }

    fun retainedBytes(): Long = synchronized(lock) { candidates.sumOf { it.bytesCharged } }

    /** Samples actually copied into the OPEN prefix buffer (proof of real retention). */
    fun prefixSamples(): Long = synchronized(lock) { openPrefix?.samples() ?: 0L }

    /** Bytes currently owned by the OPEN prefix (zero when none). */
    fun openPrefixBytes(): Long = synchronized(lock) { openPrefix?.chargedBytes ?: 0L }

    private fun endPrefixWithTerminal(prefix: OpenPrefix, reason: String) {
        releasePrefix(prefix)
        synchronized(lock) { if (openPrefix === prefix) openPrefix = null }
        logLoss("partial-discard:$reason")
        onRetentionEnded?.invoke(prefix.context)
    }

    private fun releasePrefix(prefix: OpenPrefix) {
        prefix.buffer.clear()
        prefix.chargedBytes = 0L
    }

    private fun logLoss(event: String) {
        // Count under the lock; OBSERVE outside it: the observer is a production
        // log write (LogBuffer file I/O), and blocking the sink lock on file I/O stalls every
        // budget/retention caller for the duration of a disk write.
        val count = synchronized(lock) {
            lossReasonCountsInternal.merge(event, 1, Int::plus) ?: 1
        }
        lossEventObserver?.invoke(event, count)
    }

    private fun flatten(frames: List<ShortArray>): ShortArray {
        val out = ShortArray(frames.sumOf { it.size })
        var offset = 0
        for (f in frames) {
            System.arraycopy(f, 0, out, offset, f.size)
            offset += f.size
        }
        return out
    }

    companion object {
        /** Fixed number of recordings allowed to WAIT for finalization at once (spec cut 3:
         *  replaces the aggregate byte ledger; worst case = per-clip cap 8 MiB x this count,
         *  i.e. the SAME 64 MiB the old 64 MiB aggregate ledger allowed). */
        const val MAX_PENDING_FINALIZATION = 8

        private const val BYTES_PER_SAMPLE = 2L
        private const val FIRST_CHUNK_BYTES = 4096L
    }
}

/**
 * THE EXECUTOR'S ACTUAL RESULT (spec audit): what the intent executor reported when it ran the
 * action for a capture. This is the production action-result channel — the value comes from the
 * executor's own response (an ERROR earcon, a CONFIRM_REQUIRED refusal) or from its throw, never
 * from an inference about what "probably" happened.
 */
enum class ExecutionOutcome(val wire: String) {
    Success("success"),
    Failure("failure"),
    Refused("refused"),
    Cancelled("cancelled"),

    /**
     * The call site could not observe a result (cancellation, teardown, dispatch-only action).
     * Provenance keeps `unknown/observation_unavailable` for this: it asserts nothing about what
     * the action did, because work may already have run before the observation was lost.
     */
    NotObserved("not_observed"),
}
