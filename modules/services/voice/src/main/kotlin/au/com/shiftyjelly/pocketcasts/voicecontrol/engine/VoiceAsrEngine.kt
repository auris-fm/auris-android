package au.com.shiftyjelly.pocketcasts.voicecontrol.engine

import android.Manifest
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import androidx.annotation.RequiresPermission
import au.com.shiftyjelly.pocketcasts.repositories.cloud.EarlyConnectionOpener
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackend
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrResult
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.TranslationStage
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.InProgressUtteranceReader
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.OboeConfig
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.VoiceAudioProcessor
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.VoiceSegmenterResult
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.captureTimeOfSegmentEndNs
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.captureTimeOfSegmentStartMs
import au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord
import au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.VoiceTurnRequestId
import au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.AudioFeedbackRenderer
import au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.EarconId
import au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.SpokenLine
import au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.SpokenTemplateResolver
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.PredictedIntentName
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceResponse
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.lfm.CloudEscalation
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.lfm.CloudEscalationPolicy
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.withLogicalRequest
import au.com.shiftyjelly.pocketcasts.voicecontrol.mode.ListeningMode
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.IntentRoutingInput
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.TranslationKind
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognitionContext
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognizer
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRoute
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.MicExposure
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.model.WakeOnlyRoutingEmission
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.AuthorityDecision
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.CaptureContext
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.CollectionGate
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.CollectionOutcome
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.ContributionRetentionSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.ExecutionOutcome
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SegmentObservation
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SegmentObserver
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.EarlyWakeScore
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.WakeTranscriptTrimmer
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.WakeWordDetector
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.WakeWordResult
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import timber.log.Timber

/** How close the completion band must sit to speech end for a capture to be the wake word alone. */
private const val WAKE_ONLY_TOLERANCE_MS = 120

/**
 * Handle to a [VoiceAsrEngine.start] attempt. [await] returns true once the native capture
 * pipeline is attached to the confirmed stream, or false when the attempt ended before
 * attaching (backend not ready, native attach failure, or cancellation). The caller must not
 * hand the stream to the engine until [await] returns true; until then the stream is still the
 * caller's to close, so a start that never attaches cannot leave a hot microphone behind.
 */
class CaptureAttachment internal constructor(
    private val attached: CompletableDeferred<Boolean>,
    /** The engine's session job; its liveness IS the engine running. */
    val session: kotlinx.coroutines.Job,
) {
    suspend fun await(): Boolean = attached.await()
}

@Singleton
class VoiceAsrEngine @Inject constructor(
    private val voiceAudioProcessor: VoiceAudioProcessor,
    private val utteranceFilter: UtteranceFilter,
    private val intentRecognizer: VoiceRecognizer,
    private val wakeWordDetector: WakeWordDetector,
    private val gracePeriodSignal: GracePeriodSignal,
    private val audioFeedbackRenderer: AudioFeedbackRenderer,
    private val templateResolver: SpokenTemplateResolver = SpokenTemplateResolver(emptyMap()),
    // Tests can substitute one. Production does not rely on this default: Dagger supplies every
    // constructor parameter (Kotlin defaults apply only at Kotlin call sites), and the real resolver
    // comes from VoiceControlModule.provideSpokenTemplateResolver.
    private val currentLocale: () -> Locale = { Locale.getDefault() },
    private val translationStage: TranslationStage,
    // Upload observation of the ACTUAL segment path. Optional only for Kotlin
    // test call sites; Dagger supplies the production pair. The live [collectionAuthority] is
    // consulted at EVERY retention decision — start admission, revalidation before handoff —
    // so a START-time YES can never authorize retention after withdrawal/expiry/account change.
    private val collectionAuthority: () -> AuthorityDecision,
    private val retentionSink: ContributionRetentionSink,
    private val segmentObserver: SegmentObserver,
    // Upload observation is OFF unless a composition module binds all three collaborators;
    // Dagger never applies Kotlin defaults, so an unbound constructor fails at build time.
    @ApplicationContext private val context: Context,
    /** One clock for every timing mark, so the table's differences are real quantities. The
     * table's own clock (TurnTimingRecord.clockNanos) shares this base, so request-id stamps and
     * stage marks are comparable; System.nanoTime is CLOCK_MONOTONIC, so unit tests need no
     * Android framework shadows to construct the engine. */
    private val elapsedClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    /**
     * Opens the route connection early, while the turn is still being recognised.
     *
     * Null disables the optimisation; production supplies it. An early connection only saves a
     * round trip, so every failure here is silent by construction -- the turn dials for itself.
     */
    private val earlyConnectionOpener: EarlyConnectionOpener? = null,
    /**
     * Reads the utterance the native VAD is still accumulating. Null disables early wake scoring:
     * the verdict then only exists at the endpoint, as before.
     */
    private val inProgressUtterance: InProgressUtteranceReader? = null,
    /**
     * The current route's reported output latency in ms (the barge-in onset gate anchors its
     * delay search on it, re-reading on every route change). Null when the route reports none.
     */
    private val routeOutputLatencyMs: RouteOutputLatencyMs? = null,
    /**
     * The RENDERED reference the barge-in onset gate judges against — the audio that has
     * actually sounded, per the player's render timestamp. Null falls back to the submitted
     * playback provider, which is what the endpoint filtering keeps using.
     */
    injectedOnsetReferenceProvider: OnsetReferenceProvider? = null,
    /**
     * Places an in-progress utterance's sample on the monotonic clock the reference positions
     * use, so the onset gate anchors each window's lag on its OWN capture instant. Null keeps
     * the tail-anchored fallback.
     */
    injectedUtteranceCaptureInstantMs: UtteranceCaptureInstantMs? = null,
    /**
     * The jobs this engine is still waiting on at teardown. A control substitutes a list that
     * forces the completion interleaving; production gets a fresh one per engine from
     * VoiceControlModule.provideUnfinishedProcessingJobList -- Dagger supplies every constructor
     * parameter and never applies Kotlin defaults, so a shared or scoped binding would mix two
     * engines' jobs.
     */
    private val unfinished: java.util.concurrent.CopyOnWriteArrayList<Job> =
        java.util.concurrent.CopyOnWriteArrayList(),
    /**
     * The barge-in contract's client side: genuine speech onset during a playing cloud answer
     * stops that answer (interruption section, cloud-assistant.md). Null when no sink binding
     * exists — the engine asks, the SINK decides whether anything is actually playing.
     */
    private val cloudAnswerBargeIn: au.com.shiftyjelly.pocketcasts.voicecontrol.playback.CloudAnswerBargeIn? = null,
) {

    internal var scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var processingJob: Job? = null

    // EVERY processing job stop() cancelled that has not yet finished, exposed so service teardown
    // can await them ALL before releasing the ASR backend. These run on this engine's OWN
    // `SupervisorJob + IO` scope, so joining the service scope's root does not cover them
    // A single slot is also not enough: with stop/start/stop the older native
    // call can still be running while a newer job exists, and dropping the older one would let
    // Teardown release the backend underneath it.

    /**
     * The processing jobs THIS ENGINE cancelled, so a caller can tell an expected cancellation from
     * a genuine failure: the service's teardown cancels them deliberately, and treating every
     * cancelled job as abnormal would report a normal shutdown as a held failure.
     */
    internal val cancelledProcessingJobs: Set<Job> get() = cancelledJobs.toSet()

    /** The completion cause recorded for [job], or null when it finished cleanly or is still running. */
    internal fun recordedOutcome(job: Job): Throwable? = outcomes[job]?.takeIf { it !== CLEAN_COMPLETION }

    /** Jobs this engine cancelled because a stop was requested, i.e. EXPECTED cancellation. */
    internal val cancelledByThisTeardown: Set<Job> get() = cancelledJobs.toSet()

    /**
     * Drop bookkeeping for jobs that are finished AND already judged.
     *
     * Without this a long-lived service accumulates one entry per stop, so consumed outcomes and
     * cancellation markers are pruned once they can no longer influence a verdict.
     */
    internal fun pruneConsumedBookkeeping(onlyKeep: Set<Job>) {
        // Scan the OWNERSHIP set, not the unfinished list. The completion
        // callback removes a job from `unfinished` the moment it finishes, so searching that list
        // for completed jobs found the ones already gone and retained the maps forever: outcomes,
        // cancellation markers and ownership all leaked one entry per utterance.
        val finished = ownedProcessingJobs.keys.filter { it.isCompleted && it !in onlyKeep }
        finished.forEach {
            outcomes.remove(it)
            cancelledJobs.remove(it)
            ownedProcessingJobs.remove(it)
        }
        unfinished.removeAll(finished.toSet())
    }

    private val cancelledJobs = java.util.concurrent.ConcurrentHashMap.newKeySet<Job>()

    // The cause each tracked processing job completed with, captured when it finished. Immutable
    // once recorded, so judging a job never depends on when the snapshot ran.
    private val outcomes = java.util.concurrent.ConcurrentHashMap<Job, Throwable>()

    /** Every processing job this engine created, so a pre-snapshot failure still has an owner. */
    private val ownedProcessingJobs = java.util.concurrent.ConcurrentHashMap<Job, Unit>()

    internal val unfinishedProcessingJobs: List<Job>
        // ONE atomic snapshot. `toList()` on a copy-on-write list reads size and then indexes, and a
        // completion callback removes the job from this list the moment it finishes, so the element
        // can vanish between those two reads and the index read throws. This getter is the
        // quiescence snapshot inside stopVoiceControl, where a throw is a FAILED STOP and the
        // surrounding contract is fail-closed -- a job finishing at the wrong microsecond would hold
        // a session that stopped cleanly. toArray() captures the array under the list's own lock.
        get() = unfinished.toArray().map { it as Job }

    /**
     * EVERY processing job this engine ever created, running or finished.
     *
     * [unfinishedProcessingJobs] is not enough for a verdict: a job that was removed from the
     * unfinished list — cancelled, or finished before the snapshot ran — vanished from quiescence's
     * view entirely, so a failure that happened before the snapshot was never judged. Ownership outlives
     * the unfinished list; this is the set quiescence must scan.
     */
    internal val ownedJobs: Set<Job> get() = ownedProcessingJobs.keys.toSet()

    private var playbackBufferProvider: (() -> PlaybackReference)? = null

    /**
     * The RENDERED reference the barge-in onset gate judges against — the audio that has
     * actually sounded, per the player's render timestamp. Null falls back to the submitted
     * playback provider, which the endpoint filtering keeps using.
     */
    private var onsetReferenceProvider: OnsetReferenceProvider? = injectedOnsetReferenceProvider

    /** The capture-instant placement the gate uses; constructor-injected, never replaced. */
    private val utteranceCaptureInstantMs: UtteranceCaptureInstantMs? = injectedUtteranceCaptureInstantMs

    /**
     * THE HANDOVER'S CAPTURE BINDING (voice-intents.md, "A barge-in takes over the hold"), ONE
     * atomic field: [handoverCaptureSeq] holds the seq of the capture a TRUE barge-in onset
     * interrupted, and only THAT capture's end releases the handed-over hold -- another segment's
     * local end, another capture's rejection, and another capture's dispatch, all leave it
     * waiting for the retained capture. Onset jobs (engine scope) write it; the pipeline reads
     * and clears it (CAS). [captureSeq] increments per SpeechStarted on the pipeline thread only;
     * onset jobs read it, hence @Volatile.
     */
    @Volatile
    private var captureSeq: Long = 0L

    /**
     * THE OPEN CAPTURE'S OWN SEQ, snapshotted when its SpeechStarted was processed. no-queue runs
     * recognition beside the collector, so [captureSeq] has advanced past an in-flight segment by
     * the time it reads the counter; the handover binding decisions for a segment read this
     * snapshot instead, so a later capture's start can never lend its binding to an older
     * segment.
     */
    private var openCaptureSeq: Long = NO_HANDOVER_SEQ

    /** The capture seq of the recognition currently in flight, or [NO_HANDOVER_SEQ]: the give-back
     *  may return the hold only to a capture that is STILL running — an earlier, already-ended
     *  capture's seq in the superseded slot is not a fact about the hold now. */
    private val inFlightRecognitionSeq = java.util.concurrent.atomic.AtomicLong(NO_HANDOVER_SEQ)

    /** -1 = no handover waiting; otherwise the interrupted capture's seq. */
    private val handoverCaptureSeq = java.util.concurrent.atomic.AtomicLong(NO_HANDOVER_SEQ)

    /** The onset time of the speech being captured, read off the SpeechStarted event: the VAD
     *  raised the event (and stamped it) on the audio thread, so the value is the physical
     *  onset even if a previous segment's recognition delays this event's processing. */
    @Volatile
    private var utteranceSpeechOnsetMs: Long = 0L

    /** The running onset gate for the current segment; cancelled at the segment's end. */
    private var bargeInGateJob: kotlinx.coroutines.Job? = null

    /** The no-reader onset job: tracked so the capture's release waits for its verdict. */
    private var bargeInOnsetJob: kotlinx.coroutines.Job? = null

    private var backend: AsrBackend? = null

    /** Hands an intent to the executor, with the invocation token for its result attribution
     * and the admitted request id for its timing table. */
    private var onIntent: ((VoiceIntent, InvocationToken?, String?) -> Boolean)? = null
    private var micExposureProvider: (() -> MicExposure)? = null

    @Volatile
    private var currentMode: ListeningMode = ListeningMode.Off

    /** Route CLASS frozen into each capture context; set synchronously at start()/stop(). */
    @Volatile
    private var currentRouteClass: String = AudioRoute.Unknown::class.simpleName!!

    /** Capture-session incarnation: bumped synchronously at every pipeline start. */
    @Volatile
    private var captureSessionIncarnation: Long = 0L

    /** Context whose dispatched intent is about to execute; consumed by the wrapped handler. */
    @Volatile
    private var pendingExecutionContext: CaptureContext? = null

    /**
     * ONE DISPATCH's identity. Reports are addressed by this token, never by the intent value:
     * identical intents dispatched concurrently are different invocations with different captures.
     */
    data class InvocationToken(val id: Long, val captureId: java.util.UUID)

    /**
     * One dispatch's identity plus its per-action observations, append-only:
     * every reported fact is preserved in arrival order. Settlement aggregates — the supported
     * schema can carry one outcome, so full agreement publishes it and disagreement publishes the
     * explicit unknown rather than an invented single outcome.
     */
    internal class InvocationRecord(val token: InvocationToken) {
        val observations = mutableListOf<ExecutionOutcome>()
    }

    /** Open invocations awaiting finalization; guarded by [invocationLock]. */
    private val openInvocations = java.util.concurrent.ConcurrentHashMap<Long, InvocationRecord>()

    /** Serializes one-shot token consumption against settle/stop. */
    private val invocationLock = Any()

    private val nextInvocationId = java.util.concurrent.atomic.AtomicLong()

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun start(
        backend: AsrBackend,
        audioRoute: AudioRoute,
        listeningMode: ListeningMode,
        playbackBufferProvider: () -> PlaybackReference,
        onsetReferenceProvider: OnsetReferenceProvider? = null,
        micExposureProvider: () -> MicExposure,
        // The dispatch handler receives the INVOCATION token for this specific dispatch, or null when
        // the intent belongs to no retained capture. Results are reported back against that token.
        // The admitted request id rides along so the executor can mark the utterance's timing table.
        onIntent: (VoiceIntent, InvocationToken?, String?) -> Boolean,
        // Invoked when the processing job ends for any reason, so the service can clear capture
        // state the pipeline no longer backs. The job ends on an intentional stop too; the caller
        // scopes the reaction to its start generation so only an unexpected end is acted on.
        onTerminated: () -> Unit = {},
        // Invoked just before the attachment is reported as complete, IN THE ORDER IT
        // HAPPENED: the lifecycle owner receives the attach event before any termination that
        // follows, so an attach-then-die sequence is never mistaken for a failed start.
        onAttached: () -> Unit = {},
    ): CaptureAttachment {
        this.backend = backend
        this.currentMode = listeningMode
        // The handler receives the invocation token for THIS dispatch; the binding lives in
        // invokeHandler at the dispatch sites.
        // The token binding happens INSIDE invokeHandler at the dispatch sites, NOT by wrapping
        // here: the internal dispatch sites call invokeHandler directly, and a wrapper here would
        // run it twice — the inner call would see pendingExecutionContext already consumed and
        // hand the caller a null token (found by the overlapping-dispatch control).
        this.onIntent = onIntent
        this.currentRouteClass = audioRoute::class.simpleName ?: AudioRoute.Unknown::class.simpleName!!
        captureSessionIncarnation += 1
        this.playbackBufferProvider = playbackBufferProvider
        // Only an explicitly supplied rendered provider overrides the constructor binding; a
        // caller that omits it keeps the injected one rather than losing it.
        if (onsetReferenceProvider != null) this.onsetReferenceProvider = onsetReferenceProvider
        this.micExposureProvider = micExposureProvider
        utteranceFilter.reset()

        val attached = CompletableDeferred<Boolean>()
        lateinit var started: Job
        started = scope.launch {
            Timber.i("[VoicePipeline] start route=%s bluetoothCandidate=%b", audioRoute, audioRoute is AudioRoute.BluetoothA2dpOnly)
            // Prepare the backend on every start. Not because a pause releases it — stop()
            // deliberately keeps it warm — but because the engine can be handed a backend that
            // was never prepared, and because a start that cannot be prepared must not run a
            // pipeline: an unprepared backend returns an empty result for every utterance
            // instead of failing, which is indistinguishable from speech it could not read.
            val backendReady = backend.ensureReady()
            if (backendReady.isFailure) {
                Timber.e(backendReady.exceptionOrNull(), "[VoicePipeline] ASR backend not ready — not listening")
                return@launch
            }
            // Attach the native VAD pipeline to the confirmed stream before reporting the start
            // as attached. The caller hands the stream over only on a true signal, so a start
            // that ends here leaves the stream owned by the caller and closed, never live with
            // no consumer.
            //
            // SCO ownership: a Bluetooth candidate is ACQUIRED before the engine starts, and the
            // stream opened by acquisition is the one this pipeline attaches to. Opening SCO here
            // would deadlock under the isolated-microphone rule (voice-control-core.md > Route
            // acquisition), so the engine does not perform its own SCO setup even when the route
            // is BluetoothA2dpOnly.
            if (!voiceAudioProcessor.attachCapture()) {
                Timber.e("[VoicePipeline] capture attach failed — not listening")
                return@launch
            }
            onAttached()
            attached.complete(true)
            // A Bluetooth candidate is acquired before the engine starts; the stream opened
            // by acquisition is the one this pipeline attaches to. Opening SCO here would
            // deadlock under the isolated-microphone rule (voice-control-core.md > Route
            // acquisition).
            try {
                var openContext: CaptureContext? = null
                // Samples of the CURRENT utterance's clip already collected. The clip starts from
                // zero at SpeechStarted (the native counter there is the finished-utterance
                // snapshot), so this is 0 until the segment at SpeechEnded commits the whole
                // utterance; it is kept so the final commit's budget arithmetic stays explicit.
                var accountedSamples = 0
                voiceAudioProcessor.startProcessing().collect { result ->
                    when (result) {
                        is VoiceSegmenterResult.SpeechStarted -> {
                            // PER-SPEECH IDENTITY (one failure per interrupt): every SpeechStarted
                            // carries the onset time the VAD stamped where it fired on the audio
                            // thread — processed here whenever the sequential flow reaches it
                            // (a previous segment's recognition may delay that), but never
                            // re-derived from the processing time. Independent of the barge-in
                            // gate below, whose verdict may reject or never run. The onset rides
                            // the utterance's cloud intent, and the sink compares it against its
                            // render time: an utterance whose speech started at or before the
                            // failure's render is the late tail; later speech submits.
                            utteranceSpeechOnsetMs = result.startedAtMs
                            // A new capture begins: the handover binding is per capture.
                            captureSeq += 1L
                            openCaptureSeq = captureSeq
                            // BARGE-IN (interruption contract): the user's genuine speech stops a
                            // playing cloud answer before anything else about this utterance is
                            // decided. The SINK decides whether an answer is actually playing; the
                            // result changes nothing about how this utterance is recognised or
                            // routed.
                            cloudAnswerBargeIn?.let { bargeIn ->
                                // Tracked like every job the engine waits on at teardown, so
                                // stop() cannot release the backend under a barge-in in flight.
                                // SIGNAL FILTER (recognition-pipeline.md > Signal Filter): this
                                // segmenter onset is RAW VAD output and the echo from the device's
                                // own answer can raise it. The gate judges the WHOLE segment,
                                // window by window, on the residual after subtracting the
                                // aligned, gain-fitted played reference — echo alone never
                                // stops the answer, speech mixed with it or joining later
                                // does. The decision runs INSIDE the launched job so the
                                // collection loop is never blocked; the job is cancelled at
                                // the segment's end, so a segment stays eligible only while
                                // it runs.
                                val reader = inProgressUtterance
                                if (reader == null) {
                                    // No capture reader to judge: nothing to subtract, the
                                    // onset fires as before. With a reader the gate runs on
                                    // EVERY route — wired, Bluetooth and USB routes carry echo
                                    // too; only the anchored delay window differs (the route's
                                    // reported output latency, re-read every window).
                                    val seqAtSpeechStarted = captureSeq
                                    val bargeInJob = scope.launch {
                                        if (bargeIn.stopForSpeechOnset()) applyHandoverTakeover(seqAtSpeechStarted)
                                    }
                                    bargeInOnsetJob = bargeInJob
                                    unfinished.add(bargeInJob)
                                    bargeInJob.invokeOnCompletion { unfinished.remove(bargeInJob) }
                                } else {
                                    val gate = BargeInOnsetGate(
                                        inProgressUtterance = reader,
                                        playbackBufferProvider = {
                                            // The property, not start()'s (nullable) parameter:
                                            // the pipeline lambda captures that parameter otherwise.
                                            this@VoiceAsrEngine.onsetReferenceProvider?.reference()
                                                ?: playbackBufferProvider.invoke()
                                        },
                                        captureInstantMs = this@VoiceAsrEngine.utteranceCaptureInstantMs,
                                        outputLatencyMsProvider = { routeOutputLatencyMs?.currentMs() },
                                    )
                                    val seqAtSpeechStarted = captureSeq
                                    val bargeInJob = scope.launch {
                                        if (gate.isAcceptedSpeech() && bargeIn.stopForSpeechOnset()) {
                                            applyHandoverTakeover(seqAtSpeechStarted)
                                        }
                                    }
                                    unfinished.add(bargeInJob)
                                    bargeInJob.invokeOnCompletion { unfinished.remove(bargeInJob) }
                                    bargeInGateJob = bargeInJob
                                }
                            }
                            // A new utterance must not inherit a verdict or an identity scored for
                            // the last one. Both live across the endpoint (SpeechEnded), where the
                            // endpoint path still needs them: the turn must carry the SAME id the
                            // early connection was opened under, or it replaces that connection
                            // with one no turn will ever claim.
                            inFlightUtteranceId = null
                            earlyWakeResult = null
                            earlyUtteranceGeneration = null
                            earlyScoringRetired = false
                            earlyWakeAcknowledged = false
                            // Freeze the capture context SYNCHRONOUSLY here — before any await
                            // boundary — and keep the ISSUED value for every later stage of THIS
                            // capture. Refused captures yield null and are excluded downstream.
                            // THE CLIP STARTS FROM ZERO: the native size counter at this moment is
                            // the FINISHED-utterance snapshot (it only fills at segment end), so
                            // reading or draining it here collected the PREVIOUS utterance's audio
                            // as this utterance's prefix. Admission is therefore empty-prefix and
                            // the clip grows from the segment the engine receives at SpeechEnded,
                            // which already carries the whole utterance. (The native buffer itself
                            // is left alone: recognition reads it asynchronously, and clearing it
                            // here could wipe an utterance before ASR copies it.)
                            // Per-capture model provenance: the
                            // ACTUAL selected backend's model identity, frozen with the context.
                            // The VERSION is the model's own manifest identity, never a filename.
                            val spec = backend.requiredModel
                            val asrRef = au.com.shiftyjelly.pocketcasts.voicecontrol.upload.model.ModelRef.Named(
                                spec.targetDir,
                                spec.files.firstOrNull { it.manifestId.isNotEmpty() }?.manifestId ?: "",
                            )
                            // Translation provenance is NOT knowable at capture start (the stage may
                            // or may not run for this utterance); it is recorded when observed.
                            // ONE admission attempt, gated by consent/policy and the per-clip
                            // ceiling only (core c74d7e30). There is no allowance to provision,
                            // no prepaid token to refill and no server round trip on this path:
                            // the daily limit is metered server-side at acceptance of actual audio
                            // bytes. A refusal here is therefore FINAL for this utterance and
                            // means no eligible collection, never "waiting for a batch".
                            val admission = segmentObserver.speechStartedAdmitting(
                                captureSessionIncarnation,
                                currentRouteClass,
                                // Empty-prefix admission: ZERO stays legal and the deltas from the
                                // segment at SpeechEnded grow the clip.
                                0,
                                asrRef,
                                // REAL GRACE STATE FROZEN AT SEGMENT START (spec phase 2):
                                // wake word required unless the follow-up grace window is active.
                                wakeRequired = !gracePeriodSignal.isActive.value,
                            )
                            openContext = admission?.context
                            // PER-UTTERANCE accounting: the clip starts from zero each time, so
                            // the previous utterance's committed size must never leak into this
                            // one's final-tail arithmetic.
                            accountedSamples = 0
                        }

                        is VoiceSegmenterResult.SpeechContinuing -> {
                            // NO COLLECTION HERE: the native size counter this step read is the
                            // FINISHED-utterance snapshot, not the live utterance, so a delta taken
                            // here copied the previous utterance's audio into the current clip.
                            // SpeechEnded already collects the whole utterance from the segment
                            // event, which is the only clip source.
                            // The detector scores only the first EarlyWakeScore.cutoffMillis() after
                            // onset, so for an utterance at least that long the wake answer is fully
                            // determined while the user is still speaking. Score it as soon as that
                            // much audio exists: this is what lets the verdict exist at the trailing-
                            // silence onset, and the connection open there, outside grace too.
                            // A cutoff event carries the generation of the utterance it belongs to.
                            // The event queue is FIFO but the engine is async: a cutoff for utterance
                            // A can be popped after A ended and B started. Acting on it would read
                            // B's snapshot and accept B as A — so the event's generation is matched
                            // BEFORE any score. Where no generation is known yet (no snapshot seen,
                            // segmenters that do not report it), the snapshot check inside the score
                            // remains the guard.
                            val eventGeneration = result.utteranceGeneration
                            val known = earlyUtteranceGeneration
                            if (eventGeneration != null && known != null && eventGeneration != known) {
                                Timber.i(
                                    "[VoicePipeline] stale early-wake cutoff (gen %d, current %d); dropped",
                                    eventGeneration,
                                    known,
                                )
                            } else {
                                scoreWakeEarly(expectedGeneration = eventGeneration)
                            }
                        }

                        is VoiceSegmenterResult.TrailingSilenceBegan -> {
                            // The utterance may be over: this is where the cloud connection starts
                            // opening, so the handshake overlaps the endpoint wait and ASR instead
                            // of following them. Fires once per pause, so an utterance that pauses
                            // and resumes reports it again -- the opener keys on the tag, so a
                            // repeat keeps the connection this utterance already opened rather
                            // than dialling a second one.
                            openEarlyConnectionIfAddressed()
                        }

                        is VoiceSegmenterResult.SpeechEnded -> {
                            // The segment is over: its onset gate loses eligibility. Cancelling
                            // ends the gate's wait promptly; a verdict it never reached stays
                            // unfired, exactly as an echo-only segment should.
                            bargeInGateJob?.cancel()
                            bargeInGateJob = null
                            // This utterance is over. Its identity is NOT cleared here: the
                            // endpoint path below mints, opens and transcribes under this id, and
                            // the next SpeechStarted clears it for the next utterance.
                            wakePositiveForCurrentUtterance = false
                            // The early-verdict fields are NOT reset here: this event is about to
                            // run the endpoint path, which must still see the early verdict (to
                            // score the detector once and to fire grace and the earcon once). The
                            // next SpeechStarted clears them for the next utterance.
                            val totalSamples = result.frames.sumOf { it.samples.size }
                            val durationMs = totalSamples * 1000L / 16000
                            Timber.i("[VoicePipeline] vad ~%dms (%d samples)", durationMs, totalSamples)
                            // Reserve-before-copy for the final tail too (blocker b3): the frames
                            // already exist (recognition owns them); collection copies ONLY after
                            // admitting the exact tail size, and releases on refusal/failure.
                            if (openContext != null && totalSamples > accountedSamples &&
                                segmentObserver.isRetaining(openContext!!.captureId)
                            ) {
                                val finalToken = segmentObserver.reserveDelta(openContext!!, totalSamples - accountedSamples)
                                if (finalToken != null) {
                                    var transferred = false
                                    try {
                                        val tail = shortTailOf(result.frames, accountedSamples)
                                        transferred = segmentObserver.commitDelta(openContext!!, tail, tail.size, finalToken)
                                        if (transferred) accountedSamples = totalSamples
                                    } finally {
                                        if (!transferred) segmentObserver.releaseDelta(openContext!!, finalToken)
                                    }
                                }
                            }

                            // The acoustic end is the table's zero point: the instant the user
                            // stopped speaking, after which every cost is the client's. It comes
                            // from the capture sample accounting, not "now": the endpoint wait and
                            // the delivery lag between the last captured sample and this point are
                            // CLIENT cost, and stamping it here would hide exactly the latency the
                            // table exists to measure.
                            // Absent accounting stays absent — the table starts at the endpoint.
                            val timing = TurnTimingRecord(
                                requestId = "utt-" + elapsedClockMs(),
                            )
                            // The acoustic end is marked on the record's ONE monotonic clock:
                            // the capture timestamp observation is AudioRecord's nanoTime-domain
                            // instant, the same base as TurnTimingRecord.clockNanos(), so the
                            // endpoint decision's elapsed against it is a real quantity. (The
                            // AudioRecord nanoTime base equals System.nanoTime's base — both are
                            // CLOCK_MONOTONIC.)
                            result.captureTimeOfSegmentEndNs()?.let { captureEndNs ->
                                timing.mark(TurnTimingRecord.Stage.AcousticEnd, captureEndNs)
                            }
                            // The segmenter has already decided the utterance ended by the time
                            // it reports the segment, so the decision is observed here, next to
                            // the acoustic end and distinct from it.
                            timing.mark(TurnTimingRecord.Stage.EndpointDecision, TurnTimingRecord.clockNanos())

                            val request = shouldTranscribe(result, openContext, timing, openCaptureSeq)
                            if (request != null) {
                                // Registered under the turn's ADMITTED id, the one every producer
                                // outside the engine knows: the wire request id on the route socket,
                                // the executor's logical id. CloudRequestSent, LocalActionExecuted
                                // and FirstAudible mark through the registry by that id.
                                TurnTimingRecord.registerFor(request.admittedId, timing)
                                val busyJob = recognitionJob
                                if (busyJob != null && busyJob.isActive) {
                                    // NO QUEUE: another utterance is in local recognition. This one
                                    // never starts ASR and is never processed later. Its wake result
                                    // already played WAKE_WORD and reset grace as usual; a wake-positive
                                    // utterance additionally plays ERROR once, because whatever followed
                                    // the wake word could not be acted on. A wake-negative one is silent.
                                    // Nothing is buffered for later, so audio is never acted on after
                                    // the moment it was spoken.
                                    Timber.i(
                                        "[VoicePipeline] no-queue drop (wake=%s) id=%s",
                                        request.wakePositive,
                                        request.admittedId,
                                    )
                                    if (request.wakePositive) {
                                        audioFeedbackRenderer.submitEarcon(EarconId.ERROR)
                                    }
                                    segmentObserver.cancelled(openContext, "RecognitionBusy")
                                    // A BUSY-DROPPED CAPTURE GIVES THE HOLD BACK: if this
                                    // capture's onset took the hold, its displaced predecessor is
                                    // the in-flight recognition this drop just refused, so the
                                    // hold returns to it and its end releases. If the verdict is
                                    // still in flight, the apply sees this capture's seq and gives
                                    // the hold back there — a dropped capture never reaches an end
                                    // that could release, so it must never keep the hold.
                                    if (handoverCaptureSeq.get() == openCaptureSeq) {
                                        giveHandoverBack(openCaptureSeq)
                                    } else if (bargeInOnsetJob?.isActive == true) {
                                        droppedPendingHandoverSeq.set(openCaptureSeq)
                                    }
                                    timing.publish()
                                } else {
                                    recognitionJob = scope.launch {
                                        // The collector used to catch everything inline; recognition
                                        // now runs beside it, so it catches its own faults the same
                                        // way — an ASR or routing fault must not kill the engine.
                                        val thisRecognitionSeq = request.captureSeqAtStart
                                        inFlightRecognitionSeq.set(thisRecognitionSeq)
                                        try {
                                            transcribeSegment(result, request, timing)
                                        } catch (ce: CancellationException) {
                                            throw ce
                                        } catch (e: Exception) {
                                            Timber.e(e, "[VoicePipeline] recognition failed")
                                        } finally {
                                            inFlightRecognitionSeq.compareAndSet(thisRecognitionSeq, NO_HANDOVER_SEQ)
                                            // THE SYMMETRIC RE-CHECK: the give-back may have rebound
                                            // the hold to this capture after this end's release CAS
                                            // failed against the old binding. Now that the in-flight
                                            // seq is cleared, a binding that still names THIS capture
                                            // names a finished one — CAS it away and release at once.
                                            // Whichever side wins, the hold is released exactly once.
                                            if (handoverCaptureSeq.compareAndSet(thisRecognitionSeq, NO_HANDOVER_SEQ)) {
                                                // THIS capture's id, not the stop() form: the sink can
                                                // owner-check the release against any claim still open
                                                // for this capture's dispatch.
                                                val captureId = request.capture?.captureId
                                                cloudAnswerBargeIn?.let { bargeIn ->
                                                    scope.launch { bargeIn.releaseHandedOverHold(captureId) }
                                                }
                                            }
                                        }
                                    }
                                }
                            } else {
                                // Nothing ran for this utterance: publish the table so the
                                // dropped turn is still visible with its real stages.
                                timing.publish()
                            }
                            openContext = null
                            openCaptureSeq = NO_HANDOVER_SEQ
                        }

                        is VoiceSegmenterResult.Rejected -> {
                            Timber.w("[VoicePipeline] vad rejected - %s", result.reason)
                            segmentObserver.cancelled(openContext, result.reason.name)
                            openContext = null
                            openCaptureSeq = NO_HANDOVER_SEQ
                            // THE CAPTURE ENDED WITHOUT transcribeSegment (too short, timeout):
                            // if the barge-in handed the hold to THIS capture, its end still
                            // releases it -- a rejected capture must not strand the pause. The
                            // SAME capture check as transcribeSegment: another capture's
                            // rejection must not release the retained capture's hold. The onset
                            // verdict is joined first; the sink owner-checks the release.
                            bargeInOnsetJob?.join()
                            releaseHandoverForCapture(
                                captureId = null,
                                isRetainedCapture = handoverCaptureSeq.get() == captureSeq,
                                expectedSeq = captureSeq,
                            )
                        }

                        VoiceSegmenterResult.Silence -> { /* no speech */ }
                    }
                }
            } catch (e: Exception) {
                Timber.e(e, "[VoicePipeline] audio processing failed")
            }
        }
        // If the job ends without ever attaching (backend not ready, native attach failure, or
        // cancellation before the body ran), report that the stream was never taken. Completing
        // an already-completed true is a no-op.
        processingJob = started
        started.invokeOnCompletion {
            attached.complete(false)
            onTerminated()
        }
        // Ownership and outcome at creation: registering only in stop() missed
        // work that finished and was pruned before the teardown ever looked, and gave a pre-snapshot
        // failure nowhere to live. Every processing job is owned and its terminal cause recorded the
        // moment it exists; stop() only decides which are cancelled BY US.
        ownedProcessingJobs[started] = Unit
        started.invokeOnCompletion { cause -> outcomes[started] = cause ?: CLEAN_COMPLETION }
        Timber.i("[VoicePipeline] engine start requested backend=%s mode=%s", backend::class.simpleName, listeningMode)
        return CaptureAttachment(attached, started)
    }

    // THE EXECUTOR'S ACTUAL RESULT for a dispatched intent (spec audit): called by whoever ran the
    // action — the service, not the engine — with what the executor really reported. Anything the
    // executor never reports stays unobserved; a token that is no longer open is refused.

    /**
     * the executor's actual result for one dispatch, addressed by its token
     * One-shot consumption under the invocation lock: the first
     * report consumes the token, so a later report (including the service's throw-fallback) can
     * neither duplicate nor overwrite it, and a token that is no longer open — settled, abandoned
     * or from a restarted lifecycle — is refused rather than attributed to some other capture.
     */
    // Test/diagnostic seam: opens the same invocation record a real dispatch would, so a control
    // can drive report/settle against the engine's ACTUAL structures. Never used in production.
    internal fun openInvocationForTest(captureId: java.util.UUID, id: Long): InvocationToken {
        val token = InvocationToken(id = id, captureId = captureId)
        synchronized(invocationLock) { openInvocations[token.id] = InvocationRecord(token) }
        return token
    }

    internal fun reportExecutionResult(token: InvocationToken, outcome: ExecutionOutcome): Boolean = synchronized(invocationLock) {
        // The FACT is recorded; the invocation stays OPEN. Publication happens once, at explicit
        // settlement — a first fact no longer pre-empts a later observed failure, and the
        // Finalize boundary remains the single publication point.
        val record = openInvocations[token.id] ?: return false
        if (record.token != token) return false
        record.observations += outcome
        true
    }

    /**
     * the result-or-unknown finalization boundary: the Executed join —
     * which arms publication and release — happens HERE, never at dispatch. A capture therefore
     * publishes only after its invocation is over, carrying its observed result or, if none was
     * reported, the honest schema unknown.
     */
    fun settleInvocation(token: InvocationToken): Boolean = settleAndReport(token)

    /**
     * Returns true when THIS call consumed the invocation (mismatched or already-settled tokens
     * return false and change nothing).
     */
    private fun settleAndReport(token: InvocationToken): Boolean {
        // Validate and consume in one lock interval: a remove-then-restore
        // two-step window let a concurrent report/settle lose a fact or resurrect a stopped
        // invocation. Here the stored record must match the FULL token before it is consumed.
        val record: InvocationRecord? = synchronized(invocationLock) {
            val candidate = openInvocations[token.id]
            if (candidate != null && candidate.token == token) openInvocations.remove(token.id) else null
        }
        record?.let {
            finalizePublication(it, aggregateObservations(it.observations))
            return true
        }
        return false
    }

    private fun finalizePublication(record: InvocationRecord, outcome: ExecutionOutcome?) {
        val token = record.token
        if (outcome != null) segmentObserver.noteExecutionOutcome(token.captureId, outcome)
        joinOutcome(CollectionOutcome.Executed(token.captureId, dispatchedWithoutThrowing = true))
        // THE CLAIM'S LAST CHANCE (voice-intents.md, "A barge-in takes over the hold"): if THIS
        // invocation claimed the handed-over hold and no registration adopted it (the dispatch
        // was refused -- prepare, claim, superseded -- before routeTurn, or the invocation was
        // abandoned by a stop/restart), the finalization releases it: every exit funnels through
        // here, so no refusal can strand the episode paused. A registered turn has made the
        // claim its own (Owned), so this is a no-op for it.
        if (handoverClaimTokenId.compareAndSet(token.id, -1L)) {
            val bargeIn = cloudAnswerBargeIn
            if (bargeIn != null) scope.launch { bargeIn.releaseUnclaimedHandover(token.captureId) }
        }
    }

    /**
     * restart ownership: a stop ends every open invocation. Each is finalized
     * with an explicit unknown — the dispatch DID happen, only its result was never observed — so
     * an abandoned capture still publishes instead of leaking retained.
     */
    private fun clearInvocationOwnership() {
        val abandoned: List<InvocationRecord> = synchronized(invocationLock) {
            val open = openInvocations.values.toList()
            openInvocations.clear()
            open
        }
        // An abandoned invocation publishes its supported aggregate — the agreed fact, or the
        // explicit unknown when observations disagree — never an invented claim over known facts
        // never silence over a loss.
        abandoned.forEach { finalizePublication(it, aggregateObservations(it.observations)) }
    }

    /**
     * Dispatch through the token-binding seam: the token is bound BEFORE the handler runs, so a
     * result can never beat the binding or be attributed by intent value, and the Executed join
     * is DEFERRED to the token's finalization (settle/report/stop-time abandonment) — that join
     * arms publication. The return value is OWNERSHIP: true when the handler took responsibility
     * for the utterance's no-queue execution signal (the real dispatcher settles it on every
     * exit), false when it did not dispatch it — then the engine completes the signal itself.
     * A synchronous throw still settles the token first.
     */
    private suspend fun invokeHandler(handler: ((VoiceIntent, InvocationToken?, String?) -> Boolean), intent: VoiceIntent, admittedId: String?): Boolean {
        val capture = pendingExecutionContext
        pendingExecutionContext = null
        val token = capture?.let { InvocationToken(id = nextInvocationId.incrementAndGet(), captureId = it.captureId) }
        if (token != null) synchronized(invocationLock) { openInvocations[token.id] = InvocationRecord(token) }
        // THE DISPATCH CLAIMS THE HANDED-OVER HOLD SYNCHRONOUSLY, BEFORE CONTROL RETURNS TO THE
        // ENGINE (voice-intents.md, "A barge-in takes over the hold"): the retained capture's
        // finally cannot release the hold out from under a dispatch still in flight. The claim
        // is lifted when the turn adopts the hold at commitment; a dispatch that fails before
        // commitment releases it -- here on a synchronous throw, and on the sink's own
        // pre-commitment exits (claim/prepare/admission failures).
        // ONE HANDOVER, ONE CAPTURE: only the retained capture's cloud dispatch claims the
        // handed-over hold (voice-intents.md, "A barge-in takes over the hold"); another
        // capture's dispatch runs without touching it. The claiming INVOCATION is recorded, so
        // its settlement can release an un-adopted claim.
        if (intent is VoiceIntent.CloudRoute && token != null && handoverOfPendingCapture) {
            // The token is recorded ONLY for a claim that happened: a refusal (no waiting handover
            // -- a release or a supersession got there first) must leave the ledger alone, so it
            // cannot overwrite a real pending claim's token and strand that claim at settlement.
            if (cloudAnswerBargeIn?.claimHandedOverHold(token.captureId) == true) {
                handoverClaimTokenId.set(token.id)
            }
        }
        try {
            return handler(intent, token, admittedId)
        } catch (t: Throwable) {
            // A SYNCHRONOUS handler throw must not strand the token: settle it here so the
            // invocation finalizes (recorded fact or explicit unknown) exactly once. The
            // settlement also releases an un-adopted handover claim (below).
            if (token != null) settleInvocation(token)
            throw t
        }
        // THE HANDLER IS FIRE-AND-FORGET (VoiceIntentDispatcher launches the executor): the claim
        // is NOT released here -- it is released when the invocation SETTLES (see
        // [handoverClaimTokenId] at [settleAndReport]), the boundary every exit (executor finally,
        // debounce refusal, throw) funnels through.
    }

    fun updateListeningMode(mode: ListeningMode) {
        currentMode = mode
        Timber.i("[VoicePipeline] mode updated to %s", mode)
    }

    /**
     * Runs wake-word detection on every utterance in both listening modes,
     * then decides whether to transcribe. Per spec:
     *
     * - Positive detection (either mode): emits WAKE_WORD earcon, opens/resets
     * grace, and forwards the complete VAD segment to ASR. Wake-positive
     * time-band trim happens on timed ASR tokens after ASR, not by cutting audio.
     * - Negative outside grace (WakeWord): drops the segment.
     * - Negative during grace (Continuous): forwards the full segment.
     * - Wake-only is decided after ASR: an empty leftover after trim is dropped before
     * routing, so it stays silent rather than spending the grace window.
     */
    private data class TranscribeRequest(
        val capture: CaptureContext?,
        /** SNAPSHOT AT THE CAPTURE'S START: this utterance's own capture seq, read when its
         *  SpeechStarted was processed — never the shared counter at recognition time, which a
         *  later capture's start has already advanced (no-queue runs recognition beside the
         *  collector). Every handover binding decision for this segment reads this, not the
         *  live counter. */
        val captureSeqAtStart: Long = NO_HANDOVER_SEQ,
        /** Records the ACTUAL translation provenance when the stage runs for this capture. */
        val noteTranslation: (au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.TranslationProvenance) -> Unit = {},
        val samples: FloatArray,
        val wakePositive: Boolean,
        val completionSample: Int = 0,
        val speechEndSample: Int = 0,
        val sampleRateHz: Int = 16000,
        /**
         * MINTED AT CAPTURE ADMISSION: the shared utterance identity for this
         * logical turn. Created when the segment is admitted for transcription,
         * before ASR/trim/translation/routing, so every diagnostic and log from
         * this point forward can name the same request. Carried through to the
         * wire request_id unchanged.
         */
        val admittedId: String,
    )

    /**
     * Whether the utterance is the wake word and nothing else, from the detector's timing rather
     * than from the text: if the completion band covers the speech, nothing was said after the
     * wake. `speechEndSample` is 0 when the segmenter does not report it, and 0 must read as
     * unknown — otherwise every capture would look wake-only and every turn would go silent.
     */
    private fun isWakeOnly(request: TranscribeRequest): Boolean = request.speechEndSample > 0 &&
        request.completionSample + (request.sampleRateHz * WAKE_ONLY_TOLERANCE_MS / 1000) >=
        request.speechEndSample

    /**
     * True when [text] carries at least one Unicode letter or number (any script).
     * Iterates code points rather than UTF-16 Char units so supplementary letters
     * and numbers (e.g. U+20000 𠀀, U+1D7DF 𝟟) are recognised correctly.
     */
    private fun hasLetterOrNumber(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            if (Character.isLetter(cp) || Character.isDigit(cp)) return true
            val cat = Character.getType(cp)
            if (cat == Character.LETTER_NUMBER.toInt() || cat == Character.OTHER_NUMBER.toInt()) return true
            i += Character.charCount(cp)
        }
        return false
    }

    /**
     * The utterance currently in flight, from trailing silence to its next resume.
     *
     * The connection is opened per UTTERANCE, and the tag must be the same one the turn will later
     * carry, so the identity has to exist before the endpoint decision -- not be minted there.
     *
     * Cleared when the NEXT utterance starts, not when this segment ends. It has to survive the
     * endpoint: the turn adopts this id as its admitted id so it claims the connection already
     * opened under it. Clearing it at the end of the segment would make the turn mint a fresh id
     * and open a second connection that no turn ever claims.
     */
    private var inFlightUtteranceId: String? = null

    /**
     * The utterance currently in local recognition, from ASR start until intent routing
     * returns. Reads the collector keeps serving capture/VAD/wake while this job runs; an
     * utterance that ends while the job is active is dropped without starting ASR.
     */
    @Volatile
    private var recognitionJob: Job? = null

    /**
     * Per-utterance execution signals, keyed by admitted id: the dispatcher completes one when
     * the LOCAL call has executed (before any spoken response renders). The no-queue slot stays
     * busy until then; a stale or other turn cannot release another's signal.
     */
    private val executionSignals = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    /**
     * The dispatcher signals that the dispatched LOCAL call for [requestId] has executed (or its
     * dispatch settled on any exit). Idempotent; unknown or null ids are ignored, so a stale or
     * other turn cannot release someone else's slot.
     */
    fun noteExecutionSettled(requestId: String?) {
        if (requestId == null) return
        executionSignals.remove(requestId)?.complete(Unit)
    }

    /**
     * Opens the route connection early, if this utterance is one the app should answer at all.
     *
     * Addressed means the app is the intended recipient: a positive wake result, or the grace
     * period that follows one. Speech that was never addressed must never open a connection -- the
     * server would learn that someone spoke near the phone.
     *
     * Only the first trailing silence of an utterance opens. Later ones are the same utterance
     * resuming, and the opener keeps the connection it already holds for that tag.
     */
    private fun openEarlyConnectionIfAddressed() {
        val opener = earlyConnectionOpener ?: return
        val addressed = currentMode == ListeningMode.Continuous || wakePositiveForCurrentUtterance
        if (!addressed) return
        val tag = inFlightUtteranceId ?: java.util.UUID.randomUUID().toString().also { inFlightUtteranceId = it }
        // The moment the early connection is REQUESTED, so the log can place it against end of
        // speech. This runs on every trailing silence, including resumes that reuse the connection
        // the opener already holds, so it is named for the request rather than a dial it may not
        // perform. The tag is logged because the turn later takes the connection by tag: a mismatch
        // between this tag and the turn's own is invisible otherwise, and would look exactly like
        // "the early connection never opened".
        Timber.i("[VoicePipeline] early connection requested tag=%s mode=%s", tag, currentMode)
        opener.openForLater(tag)
    }

    /**
     * Whether the wake result for the utterance in flight is already positive.
     *
     * Trailing silence can arrive before the wake decision is final; when it does, the connection
     * is opened later, at the moment the verdict turns positive.
     */
    private var wakePositiveForCurrentUtterance: Boolean = false

    /** The wake result scored from the in-progress utterance, or null before the cutoff was reached. */
    private var earlyWakeResult: WakeWordResult? = null

    /** The native utterance generation the early state belongs to; null until the first snapshot. */
    private var earlyUtteranceGeneration: Long? = null

    /** Set when a snapshot crossed a generation boundary: no more early scoring this utterance. */
    private var earlyScoringRetired = false

    /** Whether the early hit already fired grace and the earcon, so the finished-segment path fires them once. */
    private var earlyWakeAcknowledged = false

    /**
     * Score the wake word from the utterance in progress, once enough audio exists.
     *
     * The window handed to the detector is exactly the prefix a finished segment would give it
     * (onset-relative, [EarlyWakeScore.CUTOFF_SAMPLES] long), so the early score IS the finished
     * score, not an approximation of it. A negative result is cached too: re-scoring the same
     * window every frame would spend detector time on a decided question.
     */
    private suspend fun scoreWakeEarly(expectedGeneration: Long? = null) {
        if (earlyWakeResult != null || earlyScoringRetired) return
        val reader = inProgressUtterance ?: return
        if (!wakeWordDetector.isReady) return
        val sampleRateHz = reader.sampleRateHz()
        // ONE snapshot call: generation, onset, size and PCM under one lock. A snapshot whose
        // generation does not match this utterance describes audio across a finalization boundary;
        // it is dropped and early scoring is retired for this utterance — no retry, because the
        // endpoint path scores that utterance anyway. An event-supplied expected generation must
        // match too: the snapshot and the event that triggered this score must describe the SAME
        // utterance, not merely both be "current".
        val header = LongArray(3)
        val buffer = ShortArray(EarlyWakeScore.CUTOFF_SAMPLES * 2)
        val copied = reader.readSnapshot(buffer, header)
        if (copied <= 0) return
        val generation = header[0]
        if (expectedGeneration != null && generation != expectedGeneration) {
            Timber.i(
                "[VoicePipeline] snapshot gen %d does not match the cutoff's gen %d; dropping, endpoint will score",
                generation,
                expectedGeneration,
            )
            earlyScoringRetired = true
            return
        }
        val currentGeneration = earlyUtteranceGeneration
        when {
            currentGeneration == null -> earlyUtteranceGeneration = generation

            generation != currentGeneration -> {
                Timber.i("[VoicePipeline] early snapshot crossed an utterance boundary; dropping, endpoint will score")
                earlyScoringRetired = true
                return
            }
        }
        val onset = header[1].toInt()
        val available = header[2].toInt()
        val request = EarlyWakeScore.request(
            speechOnsetSample = onset,
            availableSamples = available,
            sampleRateHz = sampleRateHz,
            isGraceActive = currentMode == ListeningMode.Continuous,
        ) ?: return
        // The detector runs on this collector; scoring blocks the segmenter loop briefly, which the
        // native capture buffer absorbs. Scoring is once per utterance, not per frame.
        val read = copied
        if (read < request.startSample + request.lengthSamples) return
        val prefix = FloatArray(request.lengthSamples) {
            buffer[request.startSample + it].toFloat() / 32768f
        }
        val result = runCatching { wakeWordDetector.detect(prefix, sampleRateHz, 0) }.getOrElse { e ->
            // An early score that cannot be produced is not a failure the user sees: the finished
            // segment still runs the detector at the endpoint, exactly as it always did.
            Timber.w(e, "[VoicePipeline] early wake scoring failed, deferring to endpoint")
            return
        }
        Timber.i("[VoicePipeline] early wake %s", if (result.detected) "hit" else "miss")
        earlyWakeResult = result
        if (result.detected) {
            wakePositiveForCurrentUtterance = true
            acknowledgeEarlyWake()
            // The verdict now exists BEFORE the trailing-silence onset for any utterance longer
            // than the cutoff, so the onset open covers outside grace too.
            openEarlyConnectionIfAddressed()
        }
    }

    /** Fires grace and the wake earcon once per utterance, from the early hit or the endpoint. */
    private fun acknowledgeEarlyWake() {
        if (earlyWakeAcknowledged) return
        earlyWakeAcknowledged = true
        gracePeriodSignal.onWakeWordDetected()
        audioFeedbackRenderer.submitEarcon(EarconId.WAKE_WORD)
    }

    private suspend fun shouldTranscribe(
        segment: VoiceSegmenterResult.SpeechEnded,
        capture: CaptureContext?,
        timing: TurnTimingRecord,
        captureSeqAtStart: Long,
    ): TranscribeRequest? {
        // Build float samples from the segment
        val totalSamples = segment.frames.sumOf { it.samples.size }
        val floatSamples = FloatArray(totalSamples)
        var offset = 0
        for (frame in segment.frames) {
            for (i in frame.samples.indices) {
                floatSamples[offset + i] = frame.samples[i].toFloat() / 32768f
            }
            offset += frame.samples.size
        }

        // Always run the wake-word detector — it's lightweight and must observe
        // every utterance so wake-word audio is always stripped and every
        // detection is acknowledged.
        val wwResult = runCatching {
            wakeWordDetector.detect(
                segment = floatSamples,
                sampleRateHz = segment.frames.firstOrNull()?.sampleRateHz ?: 16000,
                speechOnsetSample = segment.speechOnsetSample,
            )
        }.getOrElse { e ->
            Timber.w(e, "[VoicePipeline] wake detection failed, dropping segment")
            // Exactly ONE terminal before exit: the capture COMPLETES with DetectorFailed —
            // not cancelled — so the wake observation state is recorded for this capture.
            segmentObserver.wakeCompleted(
                context = capture,
                speechOnsetSample = segment.speechOnsetSample,
                speechEndSample = segment.speechEndSample,
                wakeState = SegmentObservation.WakeState.DetectorFailed,
                framesProvider = { segment.frames.map { it.samples } to (segment.frames.firstOrNull()?.sampleRateHz ?: 16000) },
            )
            return null
        }

        // Handover WITHOUT an upload-side copy: the provider runs only if revalidation passes.
        segmentObserver.wakeCompleted(
            context = capture,
            speechOnsetSample = segment.speechOnsetSample,
            speechEndSample = segment.speechEndSample,
            wakeState = if (wwResult.detected) SegmentObservation.WakeState.Detected else SegmentObservation.WakeState.NotDetected,
            // MEASURED WAKE FACTS (spec phase 2): recorded whenever the detector measured them.
            wakeMeasurement = SegmentObservation.WakeMeasurement(
                score = wwResult.confidence.takeUnless { it.isNaN() }?.toDouble(),
                threshold = wwResult.threshold.takeUnless { it.isNaN() }?.toDouble(),
            ),
            framesProvider = { segment.frames.map { it.samples } to (segment.frames.firstOrNull()?.sampleRateHz ?: 16000) },
        )

        // The final wake result, as the detector reported it. Recorded before any decision that
        // depends on it, so a negative result is still a measured stage.
        timing.mark(TurnTimingRecord.Stage.WakeResult, TurnTimingRecord.clockNanos())

        val mode = currentMode
        val wakeCmp = when {
            wwResult.threshold.isNaN() -> if (wwResult.detected) "hit" else "miss"
            wwResult.detected -> "%.3f >= %.3f".format(wwResult.confidence, wwResult.threshold)
            else -> "%.3f < %.3f".format(wwResult.confidence, wwResult.threshold)
        }

        if (wwResult.detected) {
            // Open or reset the conversation grace period. This causes
            // ListeningModePolicy to switch to Continuous for subsequent utterances.
            // When the early score already fired these for this utterance, they fire only
            // once: the user hears one earcon and grace starts once for one wake word.
            acknowledgeEarlyWake()

            Timber.i("[VoicePipeline] wake %s → ASR (hit, mode=%s)", wakeCmp, mode)
            // The verdict is final here. If the first trailing silence arrived before it (the usual
            // case outside grace), this is the moment the connection may be opened.
            wakePositiveForCurrentUtterance = true
            openEarlyConnectionIfAddressed()
            val addressed = TranscribeRequest(
                capture = capture,
                captureSeqAtStart = captureSeqAtStart,
                noteTranslation = { provenance -> capture?.let { segmentObserver.noteTranslation(it, provenance) } },
                samples = floatSamples,
                speechEndSample = segment.speechEndSample,
                sampleRateHz = segment.frames.firstOrNull()?.sampleRateHz ?: 16000,
                wakePositive = true,
                completionSample = wwResult.completionSample,
                // The identity the early connection was opened under. Reusing it here is what lets
                // the turn adopt that connection; a fresh id would open a connection no turn claims.
                admittedId = inFlightUtteranceId ?: java.util.UUID.randomUUID().toString(),
            )
            return addressed
        }

        // Negative detection
        return when (mode) {
            ListeningMode.Continuous -> {
                Timber.i("[VoicePipeline] wake %s → ASR (grace/continuous)", wakeCmp)
                TranscribeRequest(
                    capture = capture,
                    captureSeqAtStart = captureSeqAtStart,
                    noteTranslation = { provenance -> capture?.let { segmentObserver.noteTranslation(it, provenance) } },
                    samples = floatSamples,
                    wakePositive = false,
                    admittedId = inFlightUtteranceId ?: java.util.UUID.randomUUID().toString(),
                )
            }

            ListeningMode.WakeWord -> {
                // Outside grace: drop — wake word is required.
                // P1: the known wake/bleed decision that skips ASR is a
                // RECORDED fact (existing vocabulary `rejected_by_wake`), not a wait-expiry unknown.
                capture?.let { joinOutcome(CollectionOutcome.NotCollected(it.captureId, "rejected_by_wake")) }
                    ?: Timber.i("voice-capture publish: refused reason=no-capture-context stage=wake-drop")
                Timber.i("[VoicePipeline] wake %s → drop (no grace)", wakeCmp)
                null
            }

            ListeningMode.Off -> null
        }
    }

    private suspend fun transcribeSegment(
        segment: VoiceSegmenterResult.SpeechEnded,
        request: TranscribeRequest,
        timing: TurnTimingRecord,
    ) {
        // OWNERSHIP TRAILING CLEANUP: the record was registered for the admitted id before this
        // call, and ownership transfers to the async downstream only at a dispatch site (executor
        // for a local action, route sink for a cloud turn). Every exit BEFORE a dispatch — no
        // handler, router unavailable, bleed drop, ASR failure or empty/non-content transcript —
        // would leave the registry holding one live entry forever, so the finally finishes any
        // record that is still registered when segment processing ends without a dispatch.
        // THE WORK MARKER COVERS ALL OF RECOGNITION, NOT JUST ROUTING (review, PR 153 round 2):
        // admission is the earliest point this utterance is pipeline work — ASR and translation
        // run inside the body — so the expiry recheck defers from here, and the matching finally
        // settles. Marking only at routing still let the deadline fire during ASR/translation.
        gracePeriodSignal.noteUtteranceInRecognition()
        // THE HANDOVER'S CAPTURE BINDING: only the capture whose onset handed the hold over
        // releases it or CLAIMS it at dispatch; another segment's local end and another
        // capture's dispatch must leave it waiting. The onset verdict is joined BEFORE the
        // binding is read, so the claim and the release decide on a settled value.
        bargeInOnsetJob?.join()
        // THE SNAPSHOT, NOT THE LIVE COUNTER: a later capture's SpeechStarted has advanced
        // [captureSeq] past this segment while its recognition is in flight (no-queue), and the
        // live counter would lend THAT capture's handover binding to this one.
        val myCaptureSeq = request.captureSeqAtStart
        val handoverOfThisCapture = handoverCaptureSeq.get() == myCaptureSeq
        // Confined to this pipeline coroutine (set here, read by invokeHandler below on the
        // same sequential flow): whether THIS capture is the handover's retained capture.
        handoverOfPendingCapture = handoverOfThisCapture
        val retainedCaptureId = request.capture?.captureId
        var dispatched = false
        var cancelled = false
        // Lines logged while this turn is in flight carry its request_id (debug-log-upload.md):
        // set at admission, cleared when the segment settles, so later lines are unattributed.
        VoiceTurnRequestId.current = request.admittedId
        try {
            transcribeSegmentBody(segment, request, timing) { dispatched = true }
        } catch (ce: java.util.concurrent.CancellationException) {
            cancelled = true
            throw ce
        } finally {
            VoiceTurnRequestId.current = null
            gracePeriodSignal.noteUtteranceSettled()
            if (!dispatched && TurnTimingRecord.isActive(request.admittedId)) {
                TurnTimingRecord.finishFor(request.admittedId, cancelled = cancelled, failed = true)
            }
            // THE ONE RELEASE POINT (voice-intents.md, "A barge-in takes over the hold"): the
            // retained capture's end, whatever its outcome, named by its capture id. The sink
            // owner-checks the rest: a claimed dispatch owns the hold until its own exits, and
            // a committed turn's hold is that turn's own.
            releaseHandoverForCapture(
                captureId = retainedCaptureId,
                isRetainedCapture = handoverOfThisCapture,
                expectedSeq = myCaptureSeq,
            )
        }
    }

    /**
     * THE TAKEOVER APPLY: this capture's onset just took the handed-over hold. If this capture's
     * recognition was ALREADY busy-dropped while the verdict was in flight, the hold goes back —
     * the dropped capture will never reach an end that could release it. Otherwise the binding
     * moves here and the displaced capture's seq is remembered, so a LATER busy-drop of this
     * capture can return the hold to the capture it displaced.
     */
    private fun applyHandoverTakeover(seqAtSpeechStarted: Long) {
        if (droppedPendingHandoverSeq.compareAndSet(seqAtSpeechStarted, NO_HANDOVER_SEQ)) {
            // THE TAKEOVER NEVER APPLIED: the binding is unchanged since the drop — still the
            // displaced capture's (or empty). A stale seq left by an EARLIER, already-settled
            // handover is not a fact about THIS hold, so the decision reads the current binding:
            // a named live capture keeps the hold (its end releases); empty, it releases at once.
            if (handoverCaptureSeq.get() == NO_HANDOVER_SEQ) releaseHandedOverHoldAtOnce()
            return
        }
        supersededHandoverSeq.set(handoverCaptureSeq.getAndSet(seqAtSpeechStarted))
    }

    /**
     * GIVE THE HOLD BACK (playback hold, "a dropped turn releases at once"): the capture that
     * took the hold was busy-dropped. If it displaced an earlier capture's binding, the hold
     * returns to that capture — it is the recognition in flight, so its end releases. If there
     * was none, the hold releases at once; nothing owns it anymore.
     */
    private fun giveHandoverBack(droppedSeq: Long) {
        val previous = supersededHandoverSeq.getAndSet(NO_HANDOVER_SEQ)
        if (previous == NO_HANDOVER_SEQ) {
            releaseHandedOverHoldAtOnce()
            return
        }
        // REBIND FIRST, RE-CHECK AFTER: the collector and the recognition job run on different
        // threads, so the recognition can finish between the in-flight read above and this set —
        // its end-release CAS (expected `previous`) then fails because the binding was still
        // elsewhere. If the seq is no longer in flight, undo the rebind and release at once. If
        // it IS still in flight, its own end-release CAS (expected `previous`) succeeds against
        // this very set — whichever thread wins, the hold is released exactly once and is never
        // left bound to a finished capture.
        handoverCaptureSeq.set(previous)
        if (inFlightRecognitionSeq.get() != previous &&
            handoverCaptureSeq.compareAndSet(previous, NO_HANDOVER_SEQ)
        ) {
            releaseHandedOverHoldAtOnce()
        }
    }

    /** Nothing owns the hold anymore — the dropped capture's displaced target already ended (or
     *  there was none): release at once rather than leave it bound to a finished capture. */
    private fun releaseHandedOverHoldAtOnce() {
        handoverCaptureSeq.set(NO_HANDOVER_SEQ)
        cloudAnswerBargeIn?.let { bargeIn ->
            scope.launch { bargeIn.releaseHandedOverHold(captureId = null) }
        }
    }

    /**
     * THE ONE RELEASE CALL, bound to the capture whose onset handed the hold over. The binding
     * is cleared with a CAS on the expected seq, so a NEWER handover (a later capture's onset)
     * is never wiped by an older capture's end.
     */
    private suspend fun releaseHandoverForCapture(captureId: java.util.UUID?, isRetainedCapture: Boolean, expectedSeq: Long) {
        if (isRetainedCapture) handoverCaptureSeq.compareAndSet(expectedSeq, NO_HANDOVER_SEQ)
        if (!isRetainedCapture) return
        cloudAnswerBargeIn?.releaseHandedOverHold(captureId)
    }

    /** The engine id of the invocation that claimed the handed-over hold, or -1. Its
     *  settlement releases the claim if no registration adopted it. Atomic: the claim happens
     *  on the pipeline coroutine, the settlement on the dispatcher's IO executor. */
    private val handoverClaimTokenId = java.util.concurrent.atomic.AtomicLong(-1L)

    /**
     * THE BINDING A TAKEOVER DISPLACED: when a capture's onset hands the hold over while
     * another capture's recognition is in flight, the displaced binding is kept here so a
     * busy-dropped takeover can give the hold back to the capture it displaced.
     */
    private val supersededHandoverSeq = java.util.concurrent.atomic.AtomicLong(NO_HANDOVER_SEQ)

    /**
     * THE CAPTURE WHOSE RECOGNITION WAS BUSY-DROPPED WHILE ITS ONSET VERDICT WAS STILL IN
     * FLIGHT: its onset apply sees its own seq here and gives the hold back instead of keeping
     * it, because the dropped capture will never reach an end that could release.
     */
    private val droppedPendingHandoverSeq = java.util.concurrent.atomic.AtomicLong(NO_HANDOVER_SEQ)

    /** Whether the capture currently in transcribeSegmentBody is the handover's retained
     *  capture. Confined to the pipeline coroutine (see transcribeSegment). */
    private var handoverOfPendingCapture: Boolean = false

    private suspend fun transcribeSegmentBody(
        segment: VoiceSegmenterResult.SpeechEnded,
        request: TranscribeRequest,
        timing: TurnTimingRecord,
        onDispatch: (toCloud: Boolean) -> Unit,
    ) {
        val b = backend ?: return
        val sampleRateHz = segment.frames.firstOrNull()?.sampleRateHz ?: 16000
        val floatSamples = request.samples

        // Filter out playback bleed before transcribing. The player's reference window carries its
        // own timeline position, and the segment carries the capture clock, so the correlator can
        // compare the two at a SHARED instant instead of at raw buffer offsets. When the stream
        // reports no timestamp, the capture time stays unknown and the correlator falls back to
        // offset matching, which is the behaviour from before a clock existed.
        val playbackReference = playbackBufferProvider?.invoke()
            ?: PlaybackReference(FloatArray(0), sampleRateHz, startPositionMs = null)
        // Named `Ms` because the correlator's clock is in milliseconds: the capture observation is
        // nanoseconds and the conversion happens here, so a reader cannot pair the two domains by
        // accident. The comment on the helper says the same thing at the point of the division.
        // The anchor describes SAMPLE 0 of the buffer the filter receives (pre-roll included):
        // the correlator aligns the whole buffer against the reference window, so the anchor must
        // be the buffer's own start, not the speech onset inside it.
        val micPositionMs = segment.captureTimeOfSegmentStartMs()
        if (!utteranceFilter.shouldProcessReference(floatSamples, false, 0, playbackReference, micPositionMs)) {
            Timber.i("[VoicePipeline] → drop (bleed filter)")
            joinOutcome(CollectionOutcome.NotCollected(request.capture?.captureId ?: return, "bleed"))
            return
        }

        // P1: freeze the invoked backend's verified loaded identity at the
        // actual invocation — carried independently of the result, so failed/empty invocations
        // keep provenance and a replacement between SpeechStarted and here cannot misattribute.
        val invokedIdentity = verifiedLoadedIdentity(b)
        request.capture?.let { segmentObserver.noteAsrInvocation(it, invokedIdentity) }
        // ASR
        val asrStartedAt = System.currentTimeMillis()
        val asrResult = try {
            b.transcribe(floatSamples, sampleRateHz)
        } catch (ce: java.util.concurrent.CancellationException) {
            // Cancellation is not a provider failure: record the known cancelled fact and rethrow
            // — nonterminal, no early publication.
            request.capture?.let { joinOutcome(CollectionOutcome.AsrCancelled(it.captureId)) }
            throw ce
        } catch (t: Throwable) {
            // A known provider failure is a RECORDED fact: failed/provider_error,
            // never a wait-expiry unknown. The AsrFailed join is a publishable terminal.
            request.capture?.let { joinOutcome(CollectionOutcome.AsrFailed(it.captureId)) }
            Timber.w(t, "[VoicePipeline] asr provider failed")
            return
        }
        timing.mark(TurnTimingRecord.Stage.AsrDone, TurnTimingRecord.clockNanos())
        val asrMs = System.currentTimeMillis() - asrStartedAt
        val durationMs = (floatSamples.size * 1000L / sampleRateHz).toInt()
        val transcript = WakeTranscriptTrimmer.commandText(
            result = asrResult,
            wakePositive = request.wakePositive,
            completionSample = request.completionSample,
            sampleRateHz = sampleRateHz,
            utteranceDurationMs = durationMs,
        )
        val trimNote = when {
            !request.wakePositive -> null
            asrResult.text != transcript -> "trim '${asrResult.text}' → '$transcript'"
            else -> null
        }
        if (transcript.isBlank() || isWakeOnly(request)) {
            Timber.i(
                "[VoicePipeline] asr %s %dms lang=%s '%s'%s → drop (%s)",
                b::class.simpleName,
                asrMs,
                asrResult.detectedLanguage ?: "?",
                asrResult.text,
                trimNote?.let { " $it" } ?: "",
                if (request.wakePositive) "wake-only" else "empty",
            )
            // P1: command trimming may remove recognized wake text, so a
            // wake-only drop is NOT necessarily an empty recognition. Only a GENUINELY empty
            // raw result is completed/empty_result; otherwise the ACTUAL transcript is
            // preserved as the recognized fact (normal trimming stays a pipeline behavior,
            // never an erasure of the observed output).
            if (asrResult.text.isNotBlank()) {
                request.capture?.let {
                    // The observed wake-positive
                    // trim consumed everything — raw text existed and the trimmed command
                    // transcript is EMPTY — so ROUTING never ran: not_run/wake_only. The
                    // time-based isWakeOnly arm of this drop (short speech, command text intact)
                    // must NOT be typed wake_only; that gate is the transcript emptiness itself.
                    // Joined FIRST so Recognized stays the candidate outcome: the transcript fact
                    // outranks the routing absence, and provenance reads both from the history.
                    if (transcript.isBlank() && WakeOnlyRoutingEmission.enabled) {
                        joinOutcome(CollectionOutcome.RoutingNone(it.captureId, "wake_only"))
                    }
                    joinOutcome(CollectionOutcome.Recognized(it.captureId, asrResult.text, asrResult.detectedLanguage))
                }
            } else {
                val captureId = request.capture?.captureId ?: run {
                    Timber.i("voice-capture publish: refused reason=no-capture-context stage=asr-empty")
                    return
                }
                // The backend MEASURED a language on this result even though it produced no text.
                // The empty-result observation is what the stage records, so the measurement rides
                // With it: a measured fact dies here otherwise.
                joinOutcome(CollectionOutcome.NotCollected(captureId, "empty", asrResult.detectedLanguage))
            }
            // No leftover command after the wake: the session started and
            // nothing was asked, so nothing is reported. (The WAKE_WORD earcon
            // already acknowledged detection.)
            return
        }
        // Task #78: a transcript with no content -- punctuation, symbols or whitespace only,
        // after the wake trim -- is not a user request. Discard it silently BEFORE translation,
        // routing or any feedback: no dialog consumption, no grace extension, no error cue.
        // Content is any Unicode letter or number, so CJK particles (停, 嗯) and digit
        // lookalikes (², ½) count as content while ".", "…" and "?!" do not.
        if (!hasLetterOrNumber(transcript)) {
            Timber.i(
                "[VoicePipeline] asr %s %dms lang=%s id=%s '%s'%s → drop (non-content)",
                b::class.simpleName,
                asrMs,
                asrResult.detectedLanguage ?: "?",
                request.admittedId,
                transcript,
                trimNote?.let { " $it" } ?: "",
            )
            // No usable command text, but the backend DID observe this transcript and DID measure a
            // language. Both are facts: the command is discarded, the observation is not, so they
            // Travel with the non-content outcome instead of dying here. The text recorded is the
            // RAW result — the observation is what ASR produced, and a trim is a pipeline behaviour,
            // never an erasure of the output.
            request.capture?.let {
                joinOutcome(
                    CollectionOutcome.NotCollected(
                        it.captureId,
                        "non_content",
                        asrResult.detectedLanguage,
                        observedText = asrResult.text,
                    ),
                )
            } ?: Timber.i("voice-capture publish: refused reason=no-capture-context stage=non-content")
            return
        }
        // Recognized: the ACTUAL trimmed transcript + detected language of THIS capture.
        request.capture?.let { joinOutcome(CollectionOutcome.Recognized(it.captureId, transcript, asrResult.detectedLanguage)) }
            ?: Timber.i("voice-capture publish: refused reason=no-capture-context stage=recognized")
        // Translate to English when the ASR backend did not already translate and
        // the detected language is not English (the SenseVoice CJK path).
        // Use the wake-trimmed transcript from LFM's WakeTranscriptTrimmer.
        val trimmedResult = asrResult.copy(text = transcript)
        val routePrep = prepareRoutingInput(trimmedResult, b)
        // OBSERVED translation provenance travels with the capture (never claimed when absent).
        routePrep.translation?.let(request.noteTranslation)
        // P1: a known translation-skip is a RECORDED fact, not unknown.
        routePrep.translationSkipReason?.let { reason ->
            request.capture?.let { ctx ->
                segmentObserver.noteTranslation(
                    ctx,
                    au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.TranslationProvenance(
                        model = au.com.shiftyjelly.pocketcasts.voicecontrol.upload.model.ModelRef.None,
                        producedResult = false,
                        translatedText = null,
                        targetLanguage = null,
                        skipReason = reason,
                    ),
                )
            }
        }
        // P1: a run-and-fail is a recorded FAILURE fact (state failed), not a skip or unknown.
        if (routePrep.translationFailed) {
            request.capture?.let { ctx ->
                segmentObserver.noteTranslation(
                    ctx,
                    au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.TranslationProvenance(
                        model = au.com.shiftyjelly.pocketcasts.voicecontrol.upload.model.ModelRef.None,
                        producedResult = false,
                        translatedText = null,
                        targetLanguage = null,
                        failedWith = "provider_error",
                    ),
                )
            }
        }
        // Source-first: lang + first quote are ASR; translate note carries the English result.
        // Printing post-translate fields first made lines like
        // Lang=en 'Play.' translate=yue→en '播放。'
        // read as English ASR that somehow translated into Chinese.
        Timber.i(
            "[VoicePipeline] asr %s %dms lang=%s id=%s '%s'%s%s",
            b::class.simpleName,
            asrMs,
            trimmedResult.detectedLanguage ?: "?",
            request.admittedId,
            trimmedResult.text,
            trimNote?.let { " $it" } ?: "",
            routePrep.translateNote?.let { " $it" } ?: "",
        )
        if (routePrep.dropWithError) {
            // Don't feed untranslated CJK into the English-only intent model.
            Timber.i("[VoicePipeline] → drop (%s)", routePrep.translateNote)
            audioFeedbackRenderer.submitEarcon(EarconId.ERROR)
            return
        }
        // "Addressed" is this segment's own wake detection, per core voice-intents.md: a Detected
        // segment that we could not route gets the spoken line, a NotDetected one keeps the earcon.
        // The grace window is true for both, so it cannot make that distinction.
        processUtterance(
            routePrep.input!!,
            addressed = request.wakePositive,
            capture = request.capture,
            admittedId = request.admittedId,
            timing = timing,
            onDispatch = onDispatch,
        )
    }

    /** Samples of [frames] beyond the first [skip] — the exact delta the producer added. */
    private fun shortTailOf(frames: List<au.com.shiftyjelly.pocketcasts.voicecontrol.audio.PcmAudioFrame>, skip: Int): ShortArray {
        var seen = 0
        val out = ShortArray((frames.sumOf { it.samples.size } - skip).coerceAtLeast(0))
        var offset = 0
        for (frame in frames) {
            if (seen + frame.samples.size <= skip) {
                seen += frame.samples.size
                continue
            }
            val from = (skip - seen).coerceIn(0, frame.samples.size)
            val len = frame.samples.size - from
            System.arraycopy(frame.samples, from, out, offset, len)
            offset += len
            seen += frame.samples.size
        }
        return out
    }

    /** Join an outcome for the capture that produced it; refused silently when uncollected. */
    private fun joinOutcome(outcome: CollectionOutcome) {
        retentionSink.joinOutcome(outcome)
    }

    /**
     * The name this intent publishes as `routing.predicted_intent`.
     *
     * The upload spec fixes the value as `<tool>.<action>` from the Voice Intents tool schema, or
     * `cloud_route` alone, derived from the intent's type and action and never from its arguments.
     */
    internal fun intentCategory(intent: VoiceIntent): String? = PredictedIntentName.of(intent)

    private suspend fun processUtterance(
        input: IntentRoutingInput,
        addressed: Boolean,
        capture: CaptureContext?,
        admittedId: String,
        timing: TurnTimingRecord? = null,
        onDispatch: (toCloud: Boolean) -> Unit = {},
    ) {
        val recognizer = intentRecognizer
        val handler = onIntent ?: run {
            // No handler is wired, so routing cannot happen for this capture. Recorded as its own
            // cause: leaving the record's routing unreported would let a misconfigured build look
            // like a clip that simply had nothing to route.
            capture?.let { joinOutcome(CollectionOutcome.RoutingFailed(it.captureId, ROUTER_NO_HANDLER)) }
            return
        }
        fun routed(category: String?, fields: Map<String, String> = emptyMap()) {
            // A null name means the schema defines no action for this intent. Routing still
            // happened -- the app decided -- so the stage is recorded; the name is simply absent
            // rather than invented.
            if (capture != null) joinOutcome(CollectionOutcome.Routed(capture.captureId, category, fields))
        }

        val ready = recognizer.ensureReady()
        if (ready.isFailure) {
            Timber.e(ready.exceptionOrNull(), "[VoicePipeline] intent not ready")
            // The router was attempted and could not be used. A fault, and the one fact that
            // explains why nothing was routed, so it is joined before returning.
            capture?.let { joinOutcome(CollectionOutcome.RoutingFailed(it.captureId, ROUTER_UNAVAILABLE)) }
            // The router never ran, which is the same class as the router's own
            // `model_not_loaded`: a turn happened and nothing an answer it. Say
            // so — silence here is the complaint this change exists to remove.
            // Deliberately not escalated: a capability failure would turn a
            // broken install into cloud traffic (see CloudEscalationPolicy).
            audioFeedbackRenderer.submitEarcon(EarconId.ERROR)
            return
        }

        // P1: the router identity is claimed only when routing
        // ACTUALLY RUNS, bound to the recognizer ACTUALLY CALLED (`recognizer`, not another
        // component's load state) — its own verified loader evidence.
        capture?.let { ctxCap ->
            recognizer.loadedModelRef()?.let { ref ->
                segmentObserver.noteRouterInvocation(ctxCap, ref)
            }
        }

        val t0 = System.currentTimeMillis()
        val ctx = VoiceRecognitionContext(
            listeningMode = currentMode,
            micExposure = micExposureProvider?.invoke() ?: MicExposure.Exposed,
        )
        // CAPTURED BEFORE the recognition suspends. Recognition can take seconds, and a wake that
        // arrives while it runs opens a NEW window: stamping the intent afterwards would attach it to
        // the window that opened during the wait, so a request issued before a successor wake would
        // act as though it belonged to the successor.
        val windowAtRequest = gracePeriodSignal.capturedGeneration()
        // PER-SPEECH IDENTITY, frozen BEFORE the recognition suspends, like the window above:
        // a SpeechStarted that lands while recognition runs is the NEXT speech and must not
        // re-stamp this utterance.
        val speechOnsetAtRequest = utteranceSpeechOnsetMs
        // THE ADMITTED IDENTITY arrives from capture admission (TranscribeRequest.admittedId),
        // minted BEFORE ASR/trim/translation so every diagnostic from that point forward names
        // the same request. A retry of the same request reuses this value; two separate user acts
        // that happen to say the same words do not. The dialog path mints its own for
        // clarification flows; this is the producer for a plain utterance.
        val outcome = recognizer.recognize(input, ctx, admittedId)
        timing?.mark(TurnTimingRecord.Stage.RoutingDone, TurnTimingRecord.clockNanos())
        val elapsedMs = System.currentTimeMillis() - t0
        val intent = outcome.intent
        val diagnostic = outcome.diagnostic

        if (intent != null) {
            Timber.i(
                "[VoicePipeline] intent %s %dms ← '%s'",
                intent,
                elapsedMs,
                input.routerTranscript,
            )
            // A cloud turn outlives the window it was issued in, so it carries
            // that window's identity and cannot extend a later one.
            routed(intentCategory(intent))
            pendingExecutionContext = capture
            onDispatch(intent is VoiceIntent.CloudRoute)
            // NO QUEUE: a local call keeps the recognition slot busy until it has EXECUTED — the
            // dispatcher signals keyed by this utterance's admitted id, before any spoken
            // response renders. A cloud answer is not local recognition; its slot ends at
            // dispatch, which is this function's return for it.
            val executionSignal = if (intent is VoiceIntent.CloudRoute) {
                null
            } else {
                CompletableDeferred<Unit>().also { executionSignals[admittedId] = it }
            }
            // STRUCTURAL COMPLETION: the handler reports ownership; if it did not take the
            // signal, the engine completes it here. The finally removes the entry on throw or
            // cancel so the map never leaks a wedge for a later utterance.
            try {
                val handled = invokeHandler(
                    handler,
                    // Bind the immutable input for this recognition, not model-authored cloud text.
                    // Local intents keep their English routing protocol unchanged.
                    (
                        if (intent is VoiceIntent.CloudRoute) {
                            intent.copy(
                                request = input.sourceTranscript ?: input.routerTranscript,
                                sourceLanguage = input.sourceLanguage?.takeIf { it.isNotBlank() },
                                // PER-SPEECH IDENTITY: this utterance's frozen speech onset time.
                                speechStartedAtMs = speechOnsetAtRequest.takeIf { it > 0 },
                            )
                        } else {
                            intent
                        }
                        )
                        .stampedForWindow(windowAtRequest)
                        // Only a CLOUD turn carries a logical identity: it is the one dispatch that is
                        // prepared once and may be retried. A local intent has no wire identity to reuse.
                        .let { it.withLogicalRequest(admittedId) },
                    admittedId,
                )
                if (!handled) executionSignal?.complete(Unit)
                executionSignal?.await()
            } finally {
                executionSignals.remove(admittedId)
            }
            // The record's lifetime transfers with the intent: the engine does NOT publish
            // here — publish() unregisters the admitted id, and the async arm downstream (the
            // executor for a local action, the route sink for a cloud turn, the audio player for
            // first audible) still marks through the registry after this dispatch returns. The
            // producer that owns the turn's end finishes and publishes the table.
            return
        }

        val stage = diagnostic?.failedStage ?: "unknown"
        val reason = diagnostic?.reason ?: "none"
        Timber.i(
            "[VoicePipeline] intent none %dms stage=%s reason=%s ← '%s'",
            elapsedMs,
            stage,
            reason,
            input.routerTranscript,
        )

        // P1: the recognizer's OWN reported decision travels — a null
        // intent is NOT always no_candidates (it may be validation or a model failure), and
        // the observation stream is NOT closed: a later cloud escalation can still supply
        // its normal outcome. NONTERMINAL fact.
        capture?.let { joinOutcome(CollectionOutcome.RoutingNone(it.captureId, diagnostic?.reason)) }

        val escalation = CloudEscalationPolicy.decide(reason, addressed)
        // THE RECORD STAYS OPEN WHILE THE CLOUD OWNS THE TURN. A local `no_intent` that escalates
        // does not end the turn: the cloud answers it, and the FIRST SOUND is what finishes the
        // table. publish() unregisters the record, so publishing here made the route sink's
        // first-audible mark land on nothing — measured on the Pixel (07:49:13), where the answer
        // played and no `first_audible` stage was ever recorded. Only a turn that ends locally
        // (rejection, earcon, spoken fallback, error) publishes at this point.
        if (escalation != CloudEscalation.DISPATCH) {
            // The router ran and produced no intent, and the turn ENDS here: no action was executed,
            // and the table says so rather than leaving the reader to infer it from a missing stage.
            // A turn that escalates has not ended -- the cloud answers it, so recording a failed
            // action would claim a failure for the very turn whose answer the table reports.
            timing?.markOutcome(TurnTimingRecord.Outcome.ActionFailed)
            timing?.publish()
        }

        // No usable intent: three outcomes, decided in one place
        // (see [CloudEscalationPolicy] for which reason lands where).
        when (escalation) {
            // A rejection, not a failure. A wake-negative capture lands here — a follow-up the wake
            // did not cover in its own segment, or speech caught from the room.
            // Heard something we could not route and the user was not addressing us: a tone is
            // all that is warranted.
            CloudEscalation.EARCON -> audioFeedbackRenderer.submitEarcon(EarconId.ERROR)

            CloudEscalation.SILENT -> Unit

            // They addressed us and we could not place it: say so in their language, falling back
            // to the earcon in a locale this build has no line for.
            CloudEscalation.SPEAK_UNROUTED -> {
                val line = SpokenLine.forKey(
                    KEY_CLOUD_UNROUTED,
                    templateResolver,
                    diagnostic?.sourceLanguage,
                )
                if (line.isBlank()) {
                    audioFeedbackRenderer.submitEarcon(EarconId.ERROR)
                } else {
                    audioFeedbackRenderer.render(VoiceResponse.Spoken(line))
                }
            }

            // Nothing was sent, but a turn happened: the earcon table already
            // requires a tone for this case.
            CloudEscalation.SPEAK_ERROR -> audioFeedbackRenderer.submitEarcon(EarconId.ERROR)

            // The client has no answer of its own, so the service gets asked —
            // through the same handler a chosen `cloud_route` uses, so
            // superseded-turn cancellation and the auto-pause obligation apply.
            CloudEscalation.DISPATCH -> {
                // THE ORIGIN IS THE ONE CAPTURED AT REGISTRATION, not the window that happens to be
                // live now. Recognition can take seconds, and a wake arriving meanwhile opens a NEW
                // window: escalating under that window would let OLD recognition consume its
                // successor's conversation. A stale origin is rejected before dispatch.
                if (!gracePeriodSignal.isCurrent(windowAtRequest)) {
                    Timber.i(
                        "[VoicePipeline] cloud escalation skipped: origin %d is no longer live",
                        windowAtRequest,
                    )
                    audioFeedbackRenderer.submitEarcon(EarconId.ERROR)
                    return
                }
                routed("cloud_escalation")
                pendingExecutionContext = capture
                Timber.i("[VoicePipeline] cloud escalation ← '%s' (reason=%s)", input.routerTranscript, reason)
                onDispatch(true)
                invokeHandler(
                    handler,
                    VoiceIntent.CloudRoute(
                        request = input.sourceTranscript ?: input.routerTranscript,
                        sourceLanguage = input.sourceLanguage?.takeIf { it.isNotBlank() },
                        tier = VoiceIntent.CloudTier.Unknown,
                        // STAMPED WITH THE CAPTURED ORIGIN, matching the window this recognition was
                        // issued under -- the same value the chosen-route path uses.
                        windowGeneration = windowAtRequest,
                        origin = VoiceIntent.CloudRouteOrigin.RoutingFailure,
                        // THE REGISTERED IDENTITY, not a second one: this escalation belongs to the SAME
                        // logical request as the recognition it follows, so a retry of that request
                        // names one identity rather than two.
                        logicalRequestId = admittedId,
                        // PER-SPEECH IDENTITY: this utterance's frozen speech onset time.
                        speechStartedAtMs = speechOnsetAtRequest.takeIf { it > 0 },
                    ),
                    admittedId,
                )
            }
        }
    }

    /**
     * Build [IntentRoutingInput] from the wake-trimmed ASR result.
     * Translation never overwrites source evidence; failures drop before routing.
     */
    private suspend fun prepareRoutingInput(
        trimmed: AsrResult,
        backend: AsrBackend,
    ): RoutePrep {
        val detected = trimmed.detectedLanguage?.lowercase()
        // Backend-native English (Canary de/es/fr→en) before the native-English branch:
        // Canary reports configured source language with English text.
        if (backend.capabilities.canTranslateToEnglish) {
            return RoutePrep(
                input = IntentRoutingInput(
                    sourceTranscript = null,
                    sourceLanguage = detected,
                    routerTranscript = trimmed.text,
                    translationKind = TranslationKind.BACKEND,
                ),
                translateNote = "translate=skip(backend)",
                dropWithError = false,
                // P1: the SEPARATE translation stage is skipped because the
                // invoked backend produced the English text in the SAME transcribe call (observed
                // output above). Capability alone never asserts a produced translation — but the
                // backend's ACTUAL English output for THIS invocation is the observed fact, and
                // the skip of the separate stage is a known fact in the owning vocabulary.
                translationSkipReason = "backend_handles_translation",
            )
        }
        if (detected == null) {
            return RoutePrep(
                input = IntentRoutingInput(
                    sourceTranscript = trimmed.text,
                    sourceLanguage = null,
                    routerTranscript = trimmed.text,
                    translationKind = TranslationKind.NONE,
                ),
                translateNote = "translate=skip(no lang)",
                dropWithError = false,
            )
        }
        if (detected == "en") {
            return RoutePrep(
                input = IntentRoutingInput(
                    sourceTranscript = trimmed.text,
                    sourceLanguage = "en",
                    routerTranscript = trimmed.text,
                    translationKind = TranslationKind.NONE,
                ),
                translateNote = null,
                dropWithError = false,
                // P1: known skip — source and target are the same language; no stage ran.
                translationSkipReason = "source_language_target_language",
            )
        }

        // Recognition never waits for a translation model: an unready model drops this
        // utterance and starts the download for the next one, so the download cannot hold
        // local recognition open.
        if (!translationStage.isReady(detected)) {
            translationStage.startDownload(detected)
            Timber.i("translation model for %s not downloaded; utterance dropped, download started", detected)
            return RoutePrep(
                input = null,
                translateNote = "translate=unready($detected)",
                dropWithError = true,
                translationSkipReason = "translator_unavailable",
            )
        }
        val translated = translationStage.translate(trimmed.text, detected).getOrElse {
            // P1: the stage ran and failed — a known failure fact.
            return RoutePrep(
                input = null,
                translateNote = "translate=fail($detected)",
                dropWithError = true,
                translationFailed = true,
            )
        }
        if (translated.isBlank()) {
            // P1: the stage RAN and returned invalid (blank) output — known FAILURE.
            return RoutePrep(
                input = null,
                translateNote = "translate=blank($detected)",
                dropWithError = true,
                translationFailed = true,
            )
        }
        // Reject no-op "translations" that would mislabel CJK as English.
        if (translated == trimmed.text) {
            // P1: a no-op string does not establish source/target equality — the stage ran
            // and produced INVALID output: known FAILURE.
            return RoutePrep(
                input = null,
                translateNote = "translate=noop($detected)",
                dropWithError = true,
                translationFailed = true,
            )
        }
        return RoutePrep(
            input = IntentRoutingInput(
                sourceTranscript = trimmed.text,
                sourceLanguage = detected,
                routerTranscript = translated,
                translationKind = TranslationKind.PLATFORM,
            ),
            translateNote = "translate=$detected→en '$translated'",
            dropWithError = false,
            // A translated RESULT was observed; the on-device model's own identity/version is not
            // observable here, so the model is honest absence rather than a fixed label.
            translation = au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.TranslationProvenance(
                model = au.com.shiftyjelly.pocketcasts.voicecontrol.upload.model.ModelRef.None,
                producedResult = true,
                // The OBSERVED result text and the target language travel as SEPARATE fields
                // the record schema has translated_text AND target_language.
                translatedText = translated,
                targetLanguage = "en",
            ),
        )
    }

    /**
     * P1: the backend's EXISTING verified loaded identity — the loader's own
     * manifest identity for the artifact it verified. When the loader cannot establish a name
     * AND version, the result is [ModelRef.None]; an empty version on a Named ref is never minted.
     */
    private fun verifiedLoadedIdentity(backend: AsrBackend): au.com.shiftyjelly.pocketcasts.voicecontrol.upload.model.ModelRef = // P1: only the backend's own successful-load evidence counts; a
        // configured requiredModel is a requirement, not evidence. Absence → None.
        backend.loadedModelRef() ?: au.com.shiftyjelly.pocketcasts.voicecontrol.upload.model.ModelRef.None

    /** The selected backend's manifest identity, when it is the component translating. */
    private fun requestTranslationProvenance(
        backend: AsrBackend,
        translatedText: String,
    ) = au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.TranslationProvenance(
        model = au.com.shiftyjelly.pocketcasts.voicecontrol.upload.model.ModelRef.Named(
            backend.requiredModel.targetDir,
            backend.requiredModel.files.firstOrNull { it.manifestId.isNotEmpty() }?.manifestId ?: "",
        ),
        producedResult = true,
        // The backend's English output IS the translated text: observed, not assumed.
        translatedText = translatedText,
        targetLanguage = "en",
    )

    private data class RoutePrep(
        val input: IntentRoutingInput?,
        val translateNote: String?,
        val dropWithError: Boolean,
        /** OBSERVED translation provenance for this capture; null = none ran.*/
        val translation: au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.TranslationProvenance? = null,
        /**
         * P1: a KNOWN skip of the separate translation stage, in the
         * existing owning vocabulary. A skip is a recorded fact, not unknown.
         */
        val translationSkipReason: String? = null,
        /** P1: the translation stage RAN and failed / returned invalid output. */
        val translationFailed: Boolean = false,
    )

    /** Shutdown bookkeeping shared by every job stop() cancels: prune finished entries, track
     *  this one until it actually finishes, and record its outcome. Only a job that was still
     *  running counts as cancelled by us — one that already failed or was cancelled elsewhere
     *  keeps its own outcome, and relabelling it as expected shutdown would hide a real failure. */
    private fun retire(job: Job?) {
        if (job == null) return
        unfinished.removeAll { it.isCompleted }
        unfinished.add(job)
        if (job.isActive) {
            cancelledJobs.add(job)
        }
        // Capture the outcome AT REGISTRATION. Waiting until the shutdown snapshot misses jobs
        // that finished (and were pruned) before it, and would replay the outcome later.
        job.invokeOnCompletion { cause ->
            // ConcurrentHashMap REJECTS null values, and a CLEAN completion has no cause, so the
            // entries are typed nullable and store a sentinel for "finished cleanly".
            outcomes[job] = cause ?: CLEAN_COMPLETION
            unfinished.remove(job)
        }
    }

    fun stop() {
        // A capture interrupted by stop() may never reach its SpeechEnded, so its `finally`
        // never runs: the engine releases any handed-over hold here, so stopping mid-utterance
        // cannot strand the player paused. The sink owner-checks; engine scope outlives stop().
        cloudAnswerBargeIn?.let { bargeIn ->
            // LAST-RESORT binding: a capture cancelled by stop() never reaches its end, so the
            // seq-bound release cannot run. The sink owner-checks whatever is still waiting.
            scope.launch { bargeIn.releaseHandedOverHold(captureId = null) }
        }
        // A stopped pipeline releases every held no-queue slot: the recognition jobs are
        // retired below, so no signal may survive a stop and wedge a later session.
        executionSignals.clear()
        // Listening closure: discard ONLY the current partial through the same serialized
        // observer lifecycle (one monitor guards pipeline events and external signals alike);
        // never resume capture to complete an example. Completed contributions survive.
        segmentObserver.listeningClosed("pipeline-stopped")
        // Every open invocation ends with the lifecycle: no result can cross a stop/restart.
        clearInvocationOwnership()
        // Keep the processing job so the SERVICE teardown can await it: this job runs on the
        // engine's OWN SupervisorJob+IO scope, so cancelling serviceScope's root does not wait for
        // It. A noncooperative ASR/native call or its `finally` can otherwise
        // outlive stop() and overlap VoiceControlService's backend release.
        retire(processingJob)
        processingJob?.cancel()
        processingJob = null
        // The recognition job runs beside the processing loop (no queue), so it needs the same
        // retirement: an in-flight recognition must not dispatch after stop(), hold the no-queue
        // slot across a restart, or outlive backend teardown.
        retire(recognitionJob)
        recognitionJob?.cancel()
        recognitionJob = null
        // Tear down native capture directly too: the processing job's flow `finally` only runs
        // when the event loop was collected, and a capture attached but never collected must
        // still be stopped. Idempotent with the flow's own teardown.
        voiceAudioProcessor.stopProcessing()
        // Listening pauses are frequent (gate conflicts, route changes), so the backend is
        // deliberately kept warm here rather than released: releasing it would force a full
        // model reload on the next start, and everything spoken during that reload is lost.
        // The ASR backend is owned by VoiceControlService and released in its teardown.
        backend = null
        Timber.i("[VoicePipeline] engine stopped")
    }

    /**
     * Stamps the window a cloud dispatch belongs to; local commands are left
     * alone, since a locally handled command is itself a fresh act.
     */
    private fun VoiceIntent.stampedForWindow(generation: Long): VoiceIntent = if (this is VoiceIntent.CloudRoute) copy(windowGeneration = generation) else this

    companion object {
        /** -1 = no handover waiting; otherwise the interrupted capture's seq. */
        const val NO_HANDOVER_SEQ = -1L

        /** Barge-in onset gate bounds: the correlator's minimum window (100 ms at 16 kHz), and the cap on how long the decision may wait for it. */
        private const val ONSET_MIN_ANALYSIS_SAMPLES = 1_600
        private const val ONSET_DECISION_BOUND_MS = 300L

        /**
         * Marks a tracked job that finished with no cause, so the outcome map never stores null
         * (ConcurrentHashMap rejects null values).
         */
        private val CLEAN_COMPLETION: Throwable = java.util.concurrent.CancellationException("finished cleanly")

        /** Client-owned wording, resolved through [SpokenLine] so a foreign locale hears the earcon. */
        private const val KEY_CLOUD_UNROUTED = "pipeline.unclear_command"

        /** The router could not be loaded, so no attempt at routing was possible. */
        private const val ROUTER_UNAVAILABLE = "router_unavailable"

        /** Nothing is wired to receive an intent, so a routed intent would have had no destination. */
        private const val ROUTER_NO_HANDLER = "no_handler"

        /**
         * the supported aggregate over one invocation's per-action observations:
         * full agreement publishes that outcome; ANY disagreement publishes null — the explicit
         * schema unknown (observation_unavailable) — because the schema carries one outcome and
         * inventing a single one over conflicting facts is the defect this channel exists to
         * prevent. Empty observations (nothing observed) also aggregate to null.
         */
        internal fun aggregateObservations(observations: List<ExecutionOutcome>): ExecutionOutcome? {
            val distinct = observations.toSet()
            if (distinct.size > 1) {
                Timber.w("[VoicePipeline] execution observations disagree (%s); recording unknown", distinct)
            }
            return if (distinct.size == 1) distinct.single() else null
        }
    }
}
