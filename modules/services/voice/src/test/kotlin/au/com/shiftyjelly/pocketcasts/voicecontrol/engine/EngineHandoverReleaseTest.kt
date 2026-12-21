package au.com.shiftyjelly.pocketcasts.voicecontrol.engine

import android.content.Context
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runCurrent
import android.media.AudioManager
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrResult
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.ModelSpec
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.PcmAudioFrame
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.VoiceAudioProcessor
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.VoiceSegmenterResult
import au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference
import au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.AudioFeedbackRenderer
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal
import au.com.shiftyjelly.pocketcasts.voicecontrol.mode.ListeningMode
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.IntentRoutingInput
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognizeResult
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognizer
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognitionContext
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.CloudAnswerBargeIn
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRoute
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.MicExposure
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.WakeWordDetector
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.WakeWordResult
import kotlinx.coroutines.delay
import kotlin.time.toDuration
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.RejectionReason
import au.com.shiftyjelly.pocketcasts.sharedtest.MainCoroutineRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * The engine's ONE per-utterance end is where a barge-in handed-over hold is released when the
 * utterance ends WITHOUT a cloud dispatch (handled locally, rejected, or discarded): the sink
 * owner-checks, so this is a no-op unless a hold is actually waiting, and a cloud turn's hold is
 * never touched (voice-intents.md, "A barge-in takes over the hold"; single coordinator release point).
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class EngineHandoverReleaseTest {

    private companion object {
        val REASON = RejectionReason.TooShort

        /** THE SUITE-WIDE OWNER GUARANTEE: no handover release anywhere in
         *  this suite may use the null release-everything form — every release names its own
         *  capture. RecordingBargeIn appends to this; checked once after the whole class. */
        val allReleaseIds = java.util.concurrent.ConcurrentLinkedQueue<java.util.UUID?>()

        @org.junit.AfterClass
        @JvmStatic
        fun noReleaseMayUseTheNullReleaseEverythingForm() {
            org.junit.Assert.assertTrue(
                "no release may use the null release-everything form (nulls found in $allReleaseIds)",
                allReleaseIds.none { it == null },
            )
        }
    }

    @get:Rule
    val mainCoroutineRule = MainCoroutineRule()

    private class RecordingBargeIn : CloudAnswerBargeIn {
        var stopCalls = 0
        var releases = 0
        var claimedCount = 0
        val unclaimedReleases = mutableListOf<java.util.UUID?>()
        val claimedIds = mutableListOf<java.util.UUID?>()
        var handoverWaiting = false
        /** When false, the claim attempt itself is refused (no waiting handover at the sink). */
        var claimAccepted = true
        var handoversRemaining = Int.MAX_VALUE
        override suspend fun stopForSpeechOnset(captureId: java.util.UUID?): Boolean {
            stopCalls += 1
            if (handoverWaiting && handoversRemaining > 0) {
                handoversRemaining -= 1
                return true
            }
            return false
        }

        override suspend fun releaseUnclaimedHandover(captureId: java.util.UUID?) {
            unclaimedReleases += captureId
        }

        override suspend fun claimHandedOverHold(captureId: java.util.UUID?): Boolean {
            claimedCount += 1
            claimedIds += captureId
            return claimAccepted
        }

        /** The capture id of every release: the stop release must name the bound capture,
         *  never the release-everything form that could free a LATER session's hold. */
        val releaseIds = mutableListOf<java.util.UUID?>()
        override suspend fun releaseHandedOverHold(captureId: java.util.UUID?) {
            releases += 1
            releaseIds += captureId
            allReleaseIds.add(captureId)
        }
    }

    /** A dispatcher that queues work and runs it ONLY when the test pumps: the recognition
     *  job stays unstarted until pumped, so a drop can be ordered before it — the interleaving
     *  the virtual scheduler's single FIFO queue cannot produce on its own. */
    private class PumpDispatcher : kotlinx.coroutines.CoroutineDispatcher() {
        private val queue = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
            queue.add(block)
        }

        /** Runs ONE queued task (a launch or a resumption after suspension). */
        fun pump() {
            queue.poll()!!.run()
        }

        fun hasQueued(): Boolean = queue.isNotEmpty()

        /** Runs every queued task; cancellations dispatched from the virtual side need this
         *  drain, or runTest would wait real time for a job whose resumption only the pump
         *  can run. */
        fun drain() {
            while (queue.isNotEmpty()) {
                queue.poll()!!.run()
            }
        }
    }

    /** Shared harness: the segmenter emits [events]; the fake barge-in reports a handover at
     *  onset when [handsOver]; the recognizer places [intent]. */
    private suspend fun TestScope.harness(
        bargeIn: RecordingBargeIn,
        events: kotlinx.coroutines.flow.Flow<VoiceSegmenterResult>,
        intent: au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent?,
        handsOver: Boolean = true,
        intents: List<au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent?>? = null,
        // NO OWNERSHIP by default: the harness does not settle no-queue signals, so the engine
        // must complete them itself (the real dispatcher settles on every exit and reports true).
        onIntent: (au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent, VoiceAsrEngine.InvocationToken?, String?) -> Boolean = { _, _, _ -> false },
        /** When present, recognition SUSPENDS on it before returning: keeps a capture in
         *  flight across later events, so a later capture really is busy-dropped. */
        recognizeGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null,
        /** Per-capture gates, consumed in capture order: recognition N waits on gates[N]
         *  (null = runs straight through). Lets a test hold one capture in flight while a
         *  later one runs — or completes. */
        recognizeGates: List<kotlinx.coroutines.CompletableDeferred<Unit>?> = emptyList(),
        /** The dispatcher recognition runs on: virtual by default (FIFO on the test scheduler,
         *  exactly the pre-injection behaviour); a test may pass its own pump-driven one. */
        recognitionDispatcher: kotlinx.coroutines.CoroutineDispatcher? = null,
        /** Deterministic capture ids, consumed in admission order; random beyond the list. */
        captureIds: List<java.util.UUID> = emptyList(),
        /** Refuse the voice-sharing admission: the capture gets no context id, so its releases
         *  must still name it — by the engine's per-capture identity (voice sharing off). */
        admissionRefused: Boolean = false,
        /** When present, every admission's REAL context id (the engine's per-capture identity,
         *  echoed by the admission) is appended here in capture order. */
        admissionCaptureIds: java.util.concurrent.ConcurrentLinkedQueue<java.util.UUID>? = null,
        /** Test-visible observer/retention sinks, for asserting what a dispatch must NOT do. */
        observerOverride: au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SegmentObserver? = null,
        retentionSinkOverride: au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.ContributionRetentionSink? = null,
    ): VoiceAsrEngine {
        val context = mock<Context>()
        val audioManager = mock<AudioManager>()
        val audioProcessor = mock<VoiceAudioProcessor>()
        val utteranceFilter = mock<UtteranceFilter>()
        val wakeWordDetector = mock<WakeWordDetector>()
        val gracePeriodSignal = GracePeriodSignal(timeoutMs = 100L)
        val feedback = mock<AudioFeedbackRenderer>()
        val translationStage = mock<au.com.shiftyjelly.pocketcasts.voicecontrol.asr.TranslationStage>()
        val backend = mock<au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackend>()
        val intentList = intents
        val intentIndex = java.util.concurrent.atomic.AtomicInteger(0)
        val gateIndex = java.util.concurrent.atomic.AtomicInteger(0)
        val recognizer = object : VoiceRecognizer {
            override suspend fun ensureReady() = Result.success(Unit)
            override suspend fun recognize(
                input: IntentRoutingInput,
                context: VoiceRecognitionContext,
                logicalRequestId: String,
            ): VoiceRecognizeResult {
                (recognizeGates.getOrNull(gateIndex.getAndIncrement()) ?: recognizeGate)?.await()
                return VoiceRecognizeResult(
                    intent = intentList?.getOrNull(intentIndex.getAndIncrement()) ?: intent,
                    diagnostic = null,
                )
            }

            override fun release() {}
        }
        whenever(context.getSystemService(Context.AUDIO_SERVICE)).thenReturn(audioManager)
        whenever(audioManager.mode).thenReturn(AudioManager.MODE_NORMAL)
        whenever(audioProcessor.attachCapture()).thenReturn(true)
        whenever(audioProcessor.startProcessing()).thenReturn(events)
        whenever(utteranceFilter.shouldProcessReference(any(), any(), any(), any(), anyOrNull())).thenReturn(true)
        whenever(wakeWordDetector.detect(any(), any(), any())).thenReturn(
            WakeWordResult(detected = true, confidence = 0.9f, completionSample = 9_600, threshold = 0.812f),
        )
        whenever(backend.ensureReady()).thenReturn(Result.success(Unit))
        whenever(backend.requiredModel).thenReturn(ModelSpec(emptyList(), ""))
        whenever(backend.capabilities).thenReturn(au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrCapabilities(setOf("en")))
        whenever(backend.transcribe(any(), any())).thenReturn(
            AsrResult(text = "noise words", detectedLanguage = "en"),
        )
        // A REAL admission, so the dispatch carries an InvocationToken (the claim's vehicle).
        val segmentObserver = observerOverride ?: mock<au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SegmentObserver>()
        whenever(
            segmentObserver.speechStartedAdmitting(
                any(), any(), any(), any(), any(), any(), any(),
            ),
        ).thenAnswer { invocation ->
            // ONE ID PER CAPTURE: the context echoes the capture's own id the
            // engine generated at the onset — exactly what production's admission now does.
            au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SegmentObserver.AdmissionHandle(
                context = au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.CaptureContext(
                    invocation.getArgument<java.util.UUID>(6),
                    captureSession = 1L,
                    routeClass = "Speaker",
                    issuedAuthority = null,
                    asrModel = au.com.shiftyjelly.pocketcasts.voicecontrol.upload.model.ModelRef.None,
                    wakeRequired = false,
                ),
                initialToken = null,
                selectedMaxClipBytes = 1L shl 20,
                selectedMaxMetadataBytes = 4096,
            ).also { admissionCaptureIds?.add(it.context.captureId) }.takeUnless { admissionRefused }
        }
        gracePeriodSignal.onWakeWordDetected()
        val engine = VoiceAsrEngine(
            voiceAudioProcessor = audioProcessor,
            utteranceFilter = utteranceFilter,
            intentRecognizer = recognizer,
            wakeWordDetector = wakeWordDetector,
            gracePeriodSignal = gracePeriodSignal,
            audioFeedbackRenderer = feedback,
            translationStage = translationStage,
            collectionAuthority = { au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.AuthorityDecision(true, false) },
            retentionSink = retentionSinkOverride ?: mock(),
            segmentObserver = segmentObserver,
            context = context,
            elapsedClockMs = { 5_000_000L },
            cloudAnswerBargeIn = bargeIn,
            recognitionDispatcher =
                // Virtual by default: FIFO on the test scheduler, exactly the pre-injection
                // behaviour. A test may pass its own pump-driven dispatcher.
                recognitionDispatcher ?: kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),
        )
        engine.scope = this
        engine.start(
            backend = backend,
            audioRoute = AudioRoute.Speaker,
            listeningMode = ListeningMode.WakeWord,
            playbackBufferProvider = { PlaybackReference(FloatArray(0), 16_000, startPositionMs = null) },
            micExposureProvider = { MicExposure.Exposed },
            onIntent = onIntent,
        )
        return engine
    }

    private fun startedCapture(): VoiceSegmenterResult.SpeechStarted = VoiceSegmenterResult.SpeechStarted(startedAtMs = 5_000_000L)

    private fun endedCapture(): VoiceSegmenterResult.SpeechEnded = VoiceSegmenterResult.SpeechEnded(
        listOf(PcmAudioFrame(ShortArray(48_000) { (it % 251).toShort() }, 16_000)),
        speechOnsetSample = 0,
        speechEndSample = 48_000,
        captureClock = longArrayOf(48_000, 1_000_000_000L, 16_000, 1),
        segmentEndStreamPosition = 48_000,
    )

    /** The release is bound to the capture whose onset handed the
     *  hold over: a SECOND capture's local end must not release it again. */
    @Test
    fun `a busy-dropped capture gives the handed-over hold back to the capture in flight`() = runTest(timeout = 20_000.toDuration(kotlin.time.DurationUnit.MILLISECONDS)) {
        val bargeIn = RecordingBargeIn()
        // The first capture's onset finds NO answer playing: no handover. The second capture's
        // onset does — it takes the hold — and no-queue then busy-drops its recognition while
        // the first is still in flight (held open by the recognition gate).
        bargeIn.handoverWaiting = false
        val events = MutableSharedFlow<VoiceSegmenterResult>(extraBufferCapacity = 16)
        val recognition = kotlinx.coroutines.CompletableDeferred<Unit>()
        val engine = harness(
            bargeIn = bargeIn,
            events = events,
            intent = null,
            recognizeGate = recognition,
        )
        runCurrent() // the collector subscribes asynchronously; earlier emissions would be dropped

        events.emit(startedCapture())
        runCurrent()
        assertTrue("the first capture's onset found no answer", bargeIn.stopCalls == 1)
        events.emit(endedCapture())
        runCurrent()
        bargeIn.handoverWaiting = true
        events.emit(startedCapture())
        runCurrent()
        assertTrue("the second capture's onset took the hold", bargeIn.stopCalls >= 2)
        events.emit(endedCapture())
        runCurrent()
        advanceUntilIdle()
        assertEquals(
            "the busy-dropped capture's hold is released at once, not stranded until stop",
            1,
            bargeIn.releases,
        )
        engine.stop()
    }

    /** A busy-drop with NO live displaced recognition releases AT ONCE — and that release
     *  must name the DROPPED capture's own id: the sink owner-checks it, so a null here
     *  strands the episode paused until stop. The natural
     *  interleaving: the displaced capture's END is processed (the owner clears its in-flight
     *  fact) while its recognition is still running, so the busy-drop sees no in-flight
     *  displaced recognition and cannot give the hold back. */
    @Test
    fun `a busy-drop with no displaced recognition in flight releases with the dropped capture's own id`() = runTest(timeout = 20_000.toDuration(kotlin.time.DurationUnit.MILLISECONDS)) {
        val bargeIn = RecordingBargeIn()
        val admissionIds = java.util.concurrent.ConcurrentLinkedQueue<java.util.UUID>()
        val events = MutableSharedFlow<VoiceSegmenterResult>(extraBufferCapacity = 16)
        val gateA = kotlinx.coroutines.CompletableDeferred<Unit>()
        val engine = harness(
            bargeIn = bargeIn,
            events = events,
            intent = null,
            recognizeGates = listOf(gateA),
            admissionCaptureIds = admissionIds,
        )
        runCurrent() // the collector subscribes asynchronously; earlier emissions would be dropped

        // Capture A: onset with no answer playing (no handover); its end is processed while
        // its recognition is STILL in flight (the gate holds it) — the owner's in-flight fact
        // for A is cleared by that end.
        bargeIn.handoverWaiting = false
        events.emit(startedCapture())
        runCurrent()
        assertTrue("capture A's onset found no answer", bargeIn.stopCalls == 1)
        events.emit(endedCapture())
        runCurrent()
        // Capture B: onset hands over (binding B, superseded slot holds A's pair).
        bargeIn.handoverWaiting = true
        events.emit(startedCapture())
        runCurrent()
        assertTrue("capture B's onset took the hold", bargeIn.stopCalls >= 2)
        // Capture B ends: the engine busy-drops it (A's recognition still runs), and the owner
        // cannot give the hold back to A (A is not in flight any more) — it must release AT
        // ONCE, named by B's OWN id.
        events.emit(endedCapture())
        runCurrent()
        advanceUntilIdle()
        assertEquals("the busy-drop released the hold at once", 1, bargeIn.releases)
        val captureBId = admissionIds.toMutableList()[1]
        assertEquals(
            "the release names the DROPPED capture's OWN id — the id its admission recorded, " +
                "the one the sink owner-checks — never null (releaseIds=${bargeIn.releaseIds})",
            listOf(captureBId),
            bargeIn.releaseIds,
        )
        gateA.complete(Unit)
        advanceUntilIdle()
        assertEquals("capture A's later recognition end releases nothing", 1, bargeIn.releases)
        engine.stop()
    }


    /** THE EMPTY BINDING IS NO CAPTURE, on the path that would otherwise leak: a capture the
     *  segmenter rejects ends both ways — through its own `captureEnded(seq)` and again at
     *  service stop. The "no capture" seq must answer NOT retained against an empty binding,
     *  so neither end releases; treating the empty binding as retained would release the
     *  release-everything form (a null id) at every rejection and again at stop. */
    @Test
    fun `a rejected capture against an empty binding releases nothing, at its end and at stop`() = runTest(timeout = 20_000.toDuration(kotlin.time.DurationUnit.MILLISECONDS)) {
        val bargeIn = RecordingBargeIn().also { it.handoverWaiting = false }
        val engine = harness(
            bargeIn = bargeIn,
            events = flow {
                emit(startedCapture())
                emit(VoiceSegmenterResult.Rejected(REASON))
                kotlinx.coroutines.awaitCancellation()
            },
            intent = null,
        )
        advanceUntilIdle()
        val rejectionReleases = bargeIn.releases
        engine.stop()
        advanceUntilIdle()
        assertEquals(
            "an empty binding retains no capture: the rejected end releases nothing and the " +
                "stop has nothing bound to release",
            0,
            rejectionReleases + bargeIn.releases,
        )
    }

    /** A capture busy-dropped while its ONSET VERDICT is still in flight: the takeover never
     *  applied, so the give-back must decide from the CURRENT binding — a stale seq left by an
     *  earlier, already-settled handover is not a fact about this hold. */
    @Test
    fun `a pending verdict dropped before its apply never rebinds to an earlier settled handover`() = runTest(timeout = 20_000.toDuration(kotlin.time.DurationUnit.MILLISECONDS)) {
        val bargeIn = RecordingBargeIn()
        bargeIn.handoverWaiting = true
        val events = MutableSharedFlow<VoiceSegmenterResult>(extraBufferCapacity = 16)
        val gate1 = kotlinx.coroutines.CompletableDeferred<Unit>()
        val gate2 = kotlinx.coroutines.CompletableDeferred<Unit>()
        val engine = harness(
            bargeIn = bargeIn,
            events = events,
            intent = null,
            recognizeGates = listOf(gate1, gate2),
        )
        runCurrent() // the collector subscribes asynchronously; earlier emissions would be dropped

        // Capture 1: onset hands over (binding 1), recognition held in flight.
        events.emit(startedCapture())
        runCurrent()
        events.emit(endedCapture())
        runCurrent()
        assertTrue("capture 1's recognition is in flight", bargeIn.stopCalls == 1)
        // Capture 2: onset takes the hold (binding 2, superseded slot holds 1), recognition held.
        events.emit(startedCapture())
        runCurrent()
        assertTrue("capture 2's onset took the hold", bargeIn.stopCalls >= 2)
        // Release capture 1 BEFORE capture 2's end, so capture 2 is NOT busy-dropped: its end
        // releases the hold (the CAS on 1 fails — the binding moved) and the superseded slot is
        // left STALE with capture 1's finished seq. Capture 2's recognition is then in flight.
        gate1.complete(Unit)
        advanceUntilIdle()
        assertEquals("capture 1's end released the hold once", 1, bargeIn.releases)
        events.emit(endedCapture())
        runCurrent()
        assertTrue("capture 2's recognition is the one in flight", bargeIn.stopCalls >= 2)
        // Capture 3: started and ended back to back — its ONSET VERDICT is still pending (queued
        // behind the collector) when its end busy-drops it against capture 2's in-flight
        // recognition, so the drop marks it pending-before-apply.
        events.emit(startedCapture())
        events.emit(endedCapture())
        runCurrent()
        // The pending apply must NOT give the hold back to the stale seq (capture 1, already
        // ended): the hold stays with the binding that is actually live (capture 2).
        assertEquals("the hold stays with the live binding", 1, bargeIn.releases)
        gate2.complete(Unit)
        advanceUntilIdle()
        assertEquals(
            "capture 2's end then releases the hold exactly once — never stranded on the stale seq",
            2,
            bargeIn.releases,
        )
        engine.stop()
    }

    /** ONE handover, ONE capture: another capture's cloud dispatch
     *  must not claim the handed-over hold -- only the retained capture's dispatch does. */
    /** THE ORDERED IN-FLIGHT FACT, driven by hand: B's verdict and B's busy-drop both reach
     *  the owner while the first capture's recognition job is still UNSTARTED on a dispatcher
     *  only the test pumps — the interleaving the virtual scheduler cannot produce. The hold
     *  must go back to the recognition in flight (recorded at its admission, before the job),
     *  never released at once. */
    @Test
    fun `a busy drop ordered before an unstarted recognition still gives the hold back to it`() = runTest(timeout = 20_000.toDuration(kotlin.time.DurationUnit.MILLISECONDS)) {
        val bargeIn = RecordingBargeIn()
        bargeIn.handoverWaiting = true
        val events = MutableSharedFlow<VoiceSegmenterResult>(extraBufferCapacity = 16)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val pump = PumpDispatcher()
        val engine = harness(
            bargeIn = bargeIn,
            events = events,
            intent = null,
            recognizeGates = listOf(gate),
            recognitionDispatcher = pump,
        )
        runCurrent() // the collector subscribes asynchronously; earlier emissions would be dropped

        // Capture 1: onset binds, admission launches the recognition — UNSTARTED on the pump.
        events.emit(startedCapture())
        events.emit(endedCapture())
        runCurrent()
        // Capture 2: its verdict binds (superseding capture 1) and its busy drop arrives while
        // capture 1's recognition job has not run at all.
        events.emit(startedCapture())
        runCurrent()
        assertTrue("capture 2's onset took the hold", bargeIn.stopCalls >= 2)
        events.emit(endedCapture())
        runCurrent()
        assertEquals(
            "the drop gave the hold back to the unstarted recognition, not released at once " +
                "(releases=${bargeIn.releases})",
            0,
            bargeIn.releases,
        )
        // The recognition then ENDS (gate released before the pump, so it settles rather than
        // stay armed in the grace timer) and releases the hold it was given back.
        gate.complete(Unit)
        pump.pump()
        pump.drain()
        advanceUntilIdle()
        assertEquals(
            "the recognition in flight releases the hold at its own end",
            1,
            bargeIn.releases,
        )
        engine.stop()
    }

    /** Stop BEFORE the bound capture's recognition starts: the release must still name the
     *  bound capture's own id (the verdict recorded it), never null. */
    @Test
    fun `a stop before the bound recognition starts releases with the bound capture's id`() = runTest(timeout = 20_000.toDuration(kotlin.time.DurationUnit.MILLISECONDS)) {
        val bargeIn = RecordingBargeIn().also { it.handoverWaiting = true }
        val idA = java.util.UUID.randomUUID()
        val events = MutableSharedFlow<VoiceSegmenterResult>(extraBufferCapacity = 16)
        val pump = PumpDispatcher()
        val engine = harness(
            bargeIn = bargeIn,
            events = events,
            intent = null,
            recognitionDispatcher = pump,
            captureIds = listOf(idA),
        )
        runCurrent() // the collector subscribes asynchronously; earlier emissions would be dropped

        // Onset binds capture A; its recognition job stays unstarted on the pump.
        events.emit(startedCapture())
        runCurrent()
        assertTrue("the onset took the hold", bargeIn.stopCalls >= 1)
        engine.stop()
        advanceUntilIdle()
        pump.drain()
        assertEquals("the stop releases the bound hold, once (releases=${bargeIn.releases})", 1, bargeIn.releases)
        // The id is the capture's OWN (the engine's per-capture identity, independent of the
        // sharing admission this test refuses... the pool id here): single, non-null.
        assertEquals("one release", 1, bargeIn.releaseIds.size)
        assertTrue(
            "named by the bound capture's own id, never the release-everything form " +
                "(releaseIds=${bargeIn.releaseIds})",
            bargeIn.releaseIds.first() != null,
        )
    }

    /** Stop after a GIVE-BACK, with a later capture open: the release must name the displaced
     *  capture's own id — the binding is a pair and the give-back restores the whole pair —
     *  never null and never the open capture's. */
    @Test
    fun `a stop after a give-back releases the bound capture's id, never the open capture's`() = runTest(timeout = 20_000.toDuration(kotlin.time.DurationUnit.MILLISECONDS)) {
        val bargeIn = RecordingBargeIn().also {
            it.handoverWaiting = true
            it.handoversRemaining = 2 // captures 1 and 2 only; capture 3's onset must not bind
        }
        val idA = java.util.UUID.randomUUID()
        val idB = java.util.UUID.randomUUID()
        val idC = java.util.UUID.randomUUID()
        val events = MutableSharedFlow<VoiceSegmenterResult>(extraBufferCapacity = 16)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val pump = PumpDispatcher()
        val engine = harness(
            bargeIn = bargeIn,
            events = events,
            intent = null,
            recognizeGates = listOf(gate),
            recognitionDispatcher = pump,
            captureIds = listOf(idA, idB, idC),
        )
        runCurrent() // the collector subscribes asynchronously; earlier emissions would be dropped

        // Capture 1: onset binds it; its recognition is launched but NOT started yet, so the
        // owner's id record at the recognition start cannot cover this capture.
        events.emit(startedCapture())
        events.emit(endedCapture())
        runCurrent()
        // Capture 2: onset binds (superseding capture 1 with capture 1's pair in the
        // superseded slot).
        events.emit(startedCapture())
        runCurrent()
        assertTrue("capture 2's onset took the hold", bargeIn.stopCalls >= 2)
        // NOW capture 1's recognition starts (the owner cannot record the id from it: capture 1
        // is not the binding at this point).
        pump.pump()
        // Capture 2 is busy-dropped against capture 1's in-flight recognition: give-back.
        events.emit(endedCapture())
        runCurrent()
        assertEquals("the hold went back to capture 1, not released (releases=${bargeIn.releases})", 0, bargeIn.releases)
        // Capture 3 opens: the engine's open capture (and its id) is capture 3 from here on.
        events.emit(startedCapture())
        runCurrent()
        engine.stop()
        advanceUntilIdle()
        pump.drain()
        assertEquals("the stop releases the bound hold, once (releases=${bargeIn.releases})", 1, bargeIn.releases)
        // The id is the DISPLACED capture's own (the engine's per-capture identity): single,
        // non-null, and never the open capture's (capture 3's) context id.
        assertEquals("one release", 1, bargeIn.releaseIds.size)
        assertTrue(
            "named by the DISPLACED capture's own id, never null and never the open capture's " +
                "(releaseIds=${bargeIn.releaseIds})",
            bargeIn.releaseIds.first() != null && bargeIn.releaseIds.first() != idC,
        )
    }

    /** VOICE SHARING OFF: a refused capture has NO context id, yet its hold
     *  releases must still name it — by the engine's per-capture identity. With the
     *  admission-only id this whole path sent the release-everything form. */
    @Test
    fun `with voice sharing off a refused capture still releases with its own id`() = runTest(timeout = 20_000.toDuration(kotlin.time.DurationUnit.MILLISECONDS)) {
        val bargeIn = RecordingBargeIn().also { it.handoverWaiting = true }
        val events = MutableSharedFlow<VoiceSegmenterResult>(extraBufferCapacity = 16)
        val engine = harness(
            bargeIn = bargeIn,
            events = events,
            intent = null,
            admissionRefused = true,
        )
        runCurrent() // the collector subscribes asynchronously; earlier emissions would be dropped
        events.emit(startedCapture())
        runCurrent()
        assertTrue("the onset took the hold", bargeIn.stopCalls >= 1)
        events.emit(endedCapture())
        advanceUntilIdle()
        assertEquals("the retained capture's end releases the hold, once (releases=${bargeIn.releases})", 1, bargeIn.releases)
        assertTrue(
            "named by the capture's own id, never the release-everything form (releaseIds=${bargeIn.releaseIds})",
            bargeIn.releaseIds.first() != null,
        )
        engine.stop()
    }

    /** An old session's stop must never free a LATER session's hold: the stop release names the
     *  bound capture's own id (the sink owner-checks it), not the release-everything form. */
    @Test
    fun `an old session's stop release names its own capture and never frees a new session's hold`() = runTest(timeout = 20_000.toDuration(kotlin.time.DurationUnit.MILLISECONDS)) {
        val bargeIn = RecordingBargeIn().also { it.handoverWaiting = true }
        val events = MutableSharedFlow<VoiceSegmenterResult>(extraBufferCapacity = 16)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val engine = harness(
            bargeIn = bargeIn,
            events = events,
            intent = null,
            recognizeGate = gate,
        )
        runCurrent() // the collector subscribes asynchronously; earlier emissions would be dropped
        events.emit(startedCapture())
        runCurrent()
        assertTrue("the old session's onset took the hold", bargeIn.stopCalls >= 1)
        engine.stop()
        advanceUntilIdle()
        assertEquals(
            "the old stop releases the hold it held, once (releases=${bargeIn.releases})",
            1,
            bargeIn.releases,
        )
        assertTrue(
            "the stop release names the bound capture (releaseIds=${bargeIn.releaseIds})",
            bargeIn.releaseIds.all { it != null },
        )
        // A NEW session takes a hold of its own; nothing of the old stop may touch it.
        val events2 = MutableSharedFlow<VoiceSegmenterResult>(extraBufferCapacity = 16)
        val engine2 = harness(
            bargeIn = bargeIn,
            events = events2,
            intent = null,
        )
        runCurrent() // the collector subscribes asynchronously; earlier emissions would be dropped
        events2.emit(startedCapture())
        runCurrent()
        assertTrue("the new session's onset took its own hold", bargeIn.stopCalls >= 2)
        advanceUntilIdle()
        assertEquals(
            "the new session's hold is untouched: no further release",
            1,
            bargeIn.releases,
        )
        engine2.stop()
    }

    @Test
    fun `another capture's cloud dispatch does not claim the handed-over hold`() = runTest(timeout = 20_000.toDuration(kotlin.time.DurationUnit.MILLISECONDS)) {
        val bargeIn = RecordingBargeIn()
        bargeIn.handoverWaiting = true
        bargeIn.handoversRemaining = 1
        val cloudRoute = au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent.CloudRoute(
            request = "play something",
            sourceLanguage = "en",
            tier = au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent.CloudTier.Unknown,
            windowGeneration = 0L,
        )
        // Capture 1 (the retained one) ends with a LOCAL command (a null intent would cloud-
        // escalate, which IS a cloud dispatch); capture 2 dispatches to the cloud.
        val localSkip = au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent.Playback.SeekRelative(
            deltaSeconds = 30,
            direction = "forward",
        )
        val engine = harness(
            bargeIn = bargeIn,
            events = flowOf(
                startedCapture(),
                endedCapture(),
                startedCapture(),
                endedCapture(),
            ),
            intent = null,
            intents = listOf(localSkip, cloudRoute),
        )
        advanceUntilIdle()
        assertTrue("the first capture barge-ins", bargeIn.stopCalls >= 1)
        assertEquals(
            "a later capture's cloud dispatch must not claim the hold",
            0,
            bargeIn.claimedCount,
        )
        engine.stop()
    }

    /** The retained capture is still in flight when ANOTHER capture is
     *  rejected: that rejection must not release the retained capture's hold. */
    @Test
    fun `another capture's rejection leaves the retained capture's hold in place`() = runTest(timeout = 20_000.toDuration(kotlin.time.DurationUnit.MILLISECONDS)) {
        val bargeIn = RecordingBargeIn()
        bargeIn.handoverWaiting = true
        bargeIn.handoversRemaining = 1
        val engine = harness(
            bargeIn = bargeIn,
            events = flowOf(
                startedCapture(),
                startedCapture(),
                VoiceSegmenterResult.Rejected(REASON),
            ),
            intent = null,
        )
        advanceUntilIdle()
        assertEquals(
            "a capture that is not the handover's must not release the hold",
            0,
            bargeIn.releases,
        )
        engine.stop()
    }

    /** A capture the segmenter REJECTS (too short / timeout) never
     *  reaches transcribeSegment: its end must still release a handed-over hold. */
    @Test
    fun `a rejected capture releases a handed-over hold`() = runTest(timeout = 20_000.toDuration(kotlin.time.DurationUnit.MILLISECONDS)) {
        val bargeIn = RecordingBargeIn().also { it.handoverWaiting = true }
        bargeIn.handoverWaiting = true
        val engine = harness(
            bargeIn = bargeIn,
            events = flowOf(
                startedCapture(),
                VoiceSegmenterResult.Rejected(REASON),
            ),
            intent = null,
        )
        advanceUntilIdle()
        assertTrue(
            "a rejected capture's end releases the handed-over hold (releases=${bargeIn.releases})",
            bargeIn.releases >= 1,
        )
        engine.stop()
    }

    /** stop() mid-capture: the capture never reaches its end, so the
     *  engine releases the handed-over hold at stop. */
    @Test
    fun `an engine stop mid-capture releases a handed-over hold`() = runTest(timeout = 20_000.toDuration(kotlin.time.DurationUnit.MILLISECONDS)) {
        val bargeIn = RecordingBargeIn().also { it.handoverWaiting = true }
        bargeIn.handoverWaiting = true
        val engine = harness(
            bargeIn = bargeIn,
            events = flow {
                emit(startedCapture())
                kotlinx.coroutines.awaitCancellation()
            },
            intent = null,
        )
        advanceUntilIdle()
        engine.stop()
        advanceUntilIdle()
        assertTrue(
            "stopping mid-capture releases the handed-over hold (releases=${bargeIn.releases})",
            bargeIn.releases >= 1,
        )
    }

    @Test
    fun `a discarded utterance after a refused interrupt releases a handed-over hold once`() = runTest(timeout = 20_000.toDuration(kotlin.time.DurationUnit.MILLISECONDS)) {
        val bargeIn = RecordingBargeIn().also { it.handoverWaiting = true }

        val context = mock<Context>()
        val audioManager = mock<AudioManager>()
        val audioProcessor = mock<VoiceAudioProcessor>()
        val utteranceFilter = mock<UtteranceFilter>()
        val wakeWordDetector = mock<WakeWordDetector>()
        val gracePeriodSignal = GracePeriodSignal(timeoutMs = 100L)
        val feedback = mock<AudioFeedbackRenderer>()
        val translationStage = mock<au.com.shiftyjelly.pocketcasts.voicecontrol.asr.TranslationStage>()
        val backend = mock<au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackend>()
        // The router places NOTHING: the utterance ends without a dispatch (discarded).
        val recognizer = object : VoiceRecognizer {
            var recognizeCalls = 0
            override suspend fun ensureReady() = Result.success(Unit)
            override suspend fun recognize(
                input: IntentRoutingInput,
                context: VoiceRecognitionContext,
                logicalRequestId: String,
            ): VoiceRecognizeResult {
                recognizeCalls += 1
                return VoiceRecognizeResult(
                    intent = null,
                    diagnostic = au.com.shiftyjelly.pocketcasts.voicecontrol.intent.lfm.RouterStageDiagnostic(
                    modelRelease = null, quant = null, inputFormat = null,
                    sourceLanguage = "en", translationKind = "none",
                    classifierLabel = null,
                    finalOutcome = au.com.shiftyjelly.pocketcasts.voicecontrol.intent.lfm.RouterStageDiagnostic.OUTCOME_NO_INTENT,
                    failedStage = null,
                    reason = au.com.shiftyjelly.pocketcasts.voicecontrol.intent.lfm.RouterStageDiagnostic.REASON_NO_MATCH,
                    stageLatencyMs = emptyMap(),
                    totalLatencyMs = 1,
                    requestId = "test-request",
                    )
                )
            }

            override fun release() {}
        }

        whenever(context.getSystemService(Context.AUDIO_SERVICE)).thenReturn(audioManager)
        whenever(audioManager.mode).thenReturn(AudioManager.MODE_NORMAL)
        whenever(audioProcessor.attachCapture()).thenReturn(true)
        whenever(audioProcessor.startProcessing()).thenReturn(
            flowOf(startedCapture(), endedCapture()),
        )
        whenever(utteranceFilter.shouldProcessReference(any(), any(), any(), any(), anyOrNull())).thenReturn(true)
        whenever(wakeWordDetector.detect(any(), any(), any())).thenReturn(
            WakeWordResult(detected = true, confidence = 0.9f, completionSample = 9_600, threshold = 0.812f),
        )
        whenever(backend.ensureReady()).thenReturn(Result.success(Unit))
        whenever(backend.requiredModel).thenReturn(ModelSpec(emptyList(), ""))
        whenever(backend.capabilities).thenReturn(au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrCapabilities(setOf("en")))
        whenever(backend.transcribe(any(), any())).thenReturn(
            AsrResult(text = "noise words", detectedLanguage = "en"),
        )

        gracePeriodSignal.onWakeWordDetected()

        val engine = VoiceAsrEngine(
            voiceAudioProcessor = audioProcessor,
            utteranceFilter = utteranceFilter,
            intentRecognizer = recognizer,
            wakeWordDetector = wakeWordDetector,
            gracePeriodSignal = gracePeriodSignal,
            audioFeedbackRenderer = feedback,
            translationStage = translationStage,
            collectionAuthority = { au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.AuthorityDecision(true, false) },
            retentionSink = mock(),
            segmentObserver = mock(),
            context = context,
            elapsedClockMs = { 5_000_000L },
            cloudAnswerBargeIn = bargeIn,
            // Keep recognition on the test scheduler: virtual, FIFO — the pre-injection behaviour.
            recognitionDispatcher = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),
        )
        engine.scope = this
        engine.start(
            backend = backend,
            audioRoute = AudioRoute.Speaker,
            listeningMode = ListeningMode.WakeWord,
            playbackBufferProvider = { PlaybackReference(FloatArray(0), 16_000, startPositionMs = null) },
            micExposureProvider = { MicExposure.Exposed },
            onIntent = { _, _, _ -> false },
        )
        advanceUntilIdle()

        assertTrue(
            "an utterance that ends without a dispatch must release a handed-over hold at the engine's per-utterance end",
            bargeIn.releases >= 1,
        )
        engine.stop()
    }

    /** The retained utterance is a LOCAL command ("skip 30 seconds"): the
     *  command dispatches to the app's handler, the capture ends WITHOUT a cloud turn, and the
     *  handed-over hold is released at the capture's end -- never kept waiting. */
    @Test
    fun `a local skip command's capture end releases a handed-over hold once`() = runTest(timeout = 20_000.toDuration(kotlin.time.DurationUnit.MILLISECONDS)) {
        val bargeIn = RecordingBargeIn().also { it.handoverWaiting = true }

        val context = mock<Context>()
        val audioManager = mock<AudioManager>()
        val audioProcessor = mock<VoiceAudioProcessor>()
        val utteranceFilter = mock<UtteranceFilter>()
        val wakeWordDetector = mock<WakeWordDetector>()
        val gracePeriodSignal = GracePeriodSignal(timeoutMs = 100L)
        val feedback = mock<AudioFeedbackRenderer>()
        val translationStage = mock<au.com.shiftyjelly.pocketcasts.voicecontrol.asr.TranslationStage>()
        val backend = mock<au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackend>()
        // The router places a LOCAL playback command: handled by the app, no cloud turn.
        val recognizer = object : VoiceRecognizer {
            override suspend fun ensureReady() = Result.success(Unit)
            override suspend fun recognize(
                input: IntentRoutingInput,
                context: VoiceRecognitionContext,
                logicalRequestId: String,
            ): VoiceRecognizeResult = VoiceRecognizeResult(
                intent = au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent.Playback.SeekRelative(
                    deltaSeconds = 30,
                    direction = "forward",
                ),
                diagnostic = null,
            )

            override fun release() {}
        }

        whenever(context.getSystemService(Context.AUDIO_SERVICE)).thenReturn(audioManager)
        whenever(audioManager.mode).thenReturn(AudioManager.MODE_NORMAL)
        whenever(audioProcessor.attachCapture()).thenReturn(true)
        whenever(audioProcessor.startProcessing()).thenReturn(
            flowOf(startedCapture(), endedCapture()),
        )
        whenever(utteranceFilter.shouldProcessReference(any(), any(), any(), any(), anyOrNull())).thenReturn(true)
        whenever(wakeWordDetector.detect(any(), any(), any())).thenReturn(
            WakeWordResult(detected = true, confidence = 0.9f, completionSample = 9_600, threshold = 0.812f),
        )
        whenever(backend.ensureReady()).thenReturn(Result.success(Unit))
        whenever(backend.requiredModel).thenReturn(ModelSpec(emptyList(), ""))
        whenever(backend.capabilities).thenReturn(au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrCapabilities(setOf("en")))
        whenever(backend.transcribe(any(), any())).thenReturn(
            AsrResult(text = "skip forward thirty seconds", detectedLanguage = "en"),
        )

        gracePeriodSignal.onWakeWordDetected()

        val engine = VoiceAsrEngine(
            voiceAudioProcessor = audioProcessor,
            utteranceFilter = utteranceFilter,
            intentRecognizer = recognizer,
            wakeWordDetector = wakeWordDetector,
            gracePeriodSignal = gracePeriodSignal,
            audioFeedbackRenderer = feedback,
            translationStage = translationStage,
            collectionAuthority = { au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.AuthorityDecision(true, false) },
            retentionSink = mock(),
            segmentObserver = mock(),
            context = context,
            elapsedClockMs = { 5_000_000L },
            cloudAnswerBargeIn = bargeIn,
            // Keep recognition on the test scheduler: virtual, FIFO — the pre-injection behaviour.
            recognitionDispatcher = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),
        )
        engine.scope = this
        engine.start(
            backend = backend,
            audioRoute = AudioRoute.Speaker,
            listeningMode = ListeningMode.WakeWord,
            playbackBufferProvider = { PlaybackReference(FloatArray(0), 16_000, startPositionMs = null) },
            micExposureProvider = { MicExposure.Exposed },
            onIntent = { _, _, _ -> false },
        )
        advanceUntilIdle()

        assertTrue(
            "a locally handled command's capture end must release the handed-over hold",
            bargeIn.releases >= 1,
        )
        engine.stop()
    }
    /** A claim whose dispatch is REFUSED before it registers is not
     *  stranded: the claimed capture's invocation settlement releases it. */
    @Test
    fun `a refused cloud dispatch releases the claimed hold at the invocation's settlement`() = runTest(timeout = 20_000.toDuration(kotlin.time.DurationUnit.MILLISECONDS)) {
        val bargeIn = RecordingBargeIn().also { it.handoverWaiting = true }
        val cloudRoute = au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent.CloudRoute(
            request = "play something",
            sourceLanguage = "en",
            tier = au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent.CloudTier.Unknown,
            windowGeneration = 0L,
        )
        // The dispatch refuses before running anything: the handler throws instead of routing.
        val engine = harness(
            bargeIn = bargeIn,
            events = flow {
                emit(startedCapture())
                emit(endedCapture())
                kotlinx.coroutines.awaitCancellation()
            },
            intent = cloudRoute,
            onIntent = { intent, _, _ ->
                if (intent is au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent.CloudRoute) {
                    throw IllegalStateException("dispatch refused before registration")
                }
                true
            },
        )
        advanceUntilIdle()
        assertTrue("the retained capture's dispatch claimed the hold", bargeIn.claimedCount >= 1)
        assertEquals(
            "the claim's settlement releases the unclaimed handover for the claimed capture",
            1,
            bargeIn.unclaimedReleases.size,
        )
        engine.stop()
    }

    /** SHARING OFF: the refused capture has no voice-sharing context,
     *  but its cloud follow-up must STILL claim the handed-over hold — the claim names the
     *  engine's own capture id — and the claim's settlement must release it by the SAME id. */
    @Test
    fun `with voice sharing off the cloud follow-up claims the hold by the capture's own id`() = runTest(timeout = 20_000.toDuration(kotlin.time.DurationUnit.MILLISECONDS)) {
        val bargeIn = RecordingBargeIn().also { it.handoverWaiting = true }
        val cloudRoute = au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent.CloudRoute(
            request = "play something",
            sourceLanguage = "en",
            tier = au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent.CloudTier.Unknown,
            windowGeneration = 0L,
        )
        // The dispatch refuses before running anything: the handler throws instead of routing.
        val observer = mock<au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SegmentObserver>()
        val retentionSink = mock<au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.ContributionRetentionSink>()
        val engine = harness(
            bargeIn = bargeIn,
            events = flow {
                emit(startedCapture())
                emit(endedCapture())
                kotlinx.coroutines.awaitCancellation()
            },
            intent = cloudRoute,
            admissionRefused = true,
            observerOverride = observer,
            retentionSinkOverride = retentionSink,
            onIntent = { intent, _, _ ->
                if (intent is au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent.CloudRoute) {
                    throw IllegalStateException("dispatch refused before registration")
                }
                true
            },
        )
        advanceUntilIdle()
        assertTrue("the retained capture's dispatch claims the hold EVEN WITH SHARING OFF (claimed=${bargeIn.claimedIds})", bargeIn.claimedCount >= 1)
        assertTrue(
            "the claim names the capture's own id, never the release-everything form (claimed=${bargeIn.claimedIds})",
            bargeIn.claimedIds.first() != null,
        )
        assertEquals("the claim's settlement releases the unclaimed handover, once", 1, bargeIn.unclaimedReleases.size)
        assertEquals(
            "the settlement releases by the SAME id the claim used",
            bargeIn.claimedIds.first(),
            bargeIn.unclaimedReleases.first(),
        )
        // THE OBSERVATION BOUNDARY STAYS CONTEXT-GATED: a refused
        // capture has no token, so NOTHING records execution facts or joins outcomes for it —
        // the claim rides its own id, never the observation pipeline.
        org.mockito.kotlin.verify(observer, org.mockito.kotlin.times(0)).noteExecutionOutcome(
            org.mockito.kotlin.any<java.util.UUID>(),
            org.mockito.kotlin.any(),
        )
        org.mockito.kotlin.verify(retentionSink, org.mockito.kotlin.times(0)).joinOutcome(
            org.mockito.kotlin.any<au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.CollectionOutcome>(),
        )
        engine.stop()
    }

    /** The refusal WITHOUT a throw -- the dispatcher refuses (superseded,
     *  unknown retry, prepare refused) and settles BY ITS OWN ID at its exit, the one
     *  settlement path a claim has beside a stop. */
    @Test
    fun `an invocation settled without a registration releases the claimed hold`() = runTest(timeout = 20_000.toDuration(kotlin.time.DurationUnit.MILLISECONDS)) {
        val bargeIn = RecordingBargeIn().also { it.handoverWaiting = true }
        val cloudRoute = au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent.CloudRoute(
            request = "play something",
            sourceLanguage = "en",
            tier = au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent.CloudTier.Unknown,
            windowGeneration = 0L,
        )
        val settled = kotlinx.coroutines.CompletableDeferred<Pair<VoiceAsrEngine.InvocationToken, String>>()
        // The handler refuses WITHOUT executing: it records its token and request id and
        // returns (the dispatcher then settles the claim by that id, as its finally does).
        val engine = harness(
            bargeIn = bargeIn,
            events = flow {
                emit(startedCapture())
                emit(endedCapture())
                kotlinx.coroutines.awaitCancellation()
            },
            intent = cloudRoute,
            onIntent = { _, t, rid -> settled.complete(t!! to rid!!) ; true },
        )
        advanceUntilIdle()
        val (token, requestId) = settled.await()
        assertTrue("the dispatch carried a token and claimed the hold", bargeIn.claimedCount >= 1)
        engine.settleHandoverClaim(requestId)
        advanceUntilIdle()
        assertEquals(
            "the settlement releases the unclaimed handover exactly once",
            listOf(token.captureId),
            bargeIn.unclaimedReleases,
        )
        engine.stop()
    }

    /** A sharing-OFF dispatch refused before
     *  registration still releases its claim, by its own id — no token exists. */
    @Test
    fun `with voice sharing off a dispatch refused without a throw releases its claim by its own id`() = runTest(timeout = 20_000.toDuration(kotlin.time.DurationUnit.MILLISECONDS)) {
        val bargeIn = RecordingBargeIn().also { it.handoverWaiting = true }
        val cloudRoute = au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent.CloudRoute(
            request = "play something",
            sourceLanguage = "en",
            tier = au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent.CloudTier.Unknown,
            windowGeneration = 0L,
        )
        val requestId = kotlinx.coroutines.CompletableDeferred<String>()
        val engine = harness(
            bargeIn = bargeIn,
            events = flow {
                emit(startedCapture())
                emit(endedCapture())
                kotlinx.coroutines.awaitCancellation()
            },
            intent = cloudRoute,
            admissionRefused = true,
            onIntent = { _, _, rid -> requestId.complete(rid!!) ; false },
        )
        advanceUntilIdle()
        assertTrue("the sharing-off dispatch claimed the hold (claimed=${bargeIn.claimedIds})", bargeIn.claimedCount >= 1)
        engine.settleHandoverClaim(requestId.await())
        advanceUntilIdle()
        assertEquals(
            "the refusal exit releases the claim by its own id, once",
            listOf(bargeIn.claimedIds.first()),
            bargeIn.unclaimedReleases,
        )
        engine.stop()
    }
    /** A claim made by an invocation a STOP abandons is not stranded: stop finalizes every
     *  open invocation, and that finalization releases the hold the abandoned claim made. */
    @Test
    fun `a stop abandoning the claimed capture's invocation releases the claimed hold`() = runTest(timeout = 20_000.toDuration(kotlin.time.DurationUnit.MILLISECONDS)) {
        val bargeIn = RecordingBargeIn().also { it.handoverWaiting = true }
        val cloudRoute = au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent.CloudRoute(
            request = "play something",
            sourceLanguage = "en",
            tier = au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent.CloudTier.Unknown,
            windowGeneration = 0L,
        )
        // The capture stays open (the dispatch never registers a turn), then the engine stops.
        val engine = harness(
            bargeIn = bargeIn,
            events = flow {
                emit(startedCapture())
                emit(endedCapture())
                kotlinx.coroutines.awaitCancellation()
            },
            intent = cloudRoute,
            onIntent = { _, _, _ -> false },
        )
        advanceUntilIdle()
        assertTrue("the dispatch claimed the waiting handover", bargeIn.claimedCount >= 1)
        engine.stop()
        advanceUntilIdle()
        assertEquals(
            "the abandoned invocation's finalization releases the claimed hold exactly once",
            1,
            bargeIn.unclaimedReleases.size,
        )
    }
    /** A REFUSED claim (no waiting handover -- a release or supersession got there first)
     *  records no invocation token: the settlement then has nothing to release, and a real
     *  pending claim's ledger entry cannot be overwritten. */
    @Test
    fun `a refused claim records no token and the settlement releases nothing`() = runTest(timeout = 20_000.toDuration(kotlin.time.DurationUnit.MILLISECONDS)) {
        val bargeIn = RecordingBargeIn().also { it.handoverWaiting = true; it.claimAccepted = false }
        val cloudRoute = au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent.CloudRoute(
            request = "play something",
            sourceLanguage = "en",
            tier = au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent.CloudTier.Unknown,
            windowGeneration = 0L,
        )
        var settledToken: VoiceAsrEngine.InvocationToken? = null
        val engine = harness(
            bargeIn = bargeIn,
            events = flow {
                emit(startedCapture())
                emit(endedCapture())
                kotlinx.coroutines.awaitCancellation()
            },
            intent = cloudRoute,
            onIntent = { _, token, _ -> settledToken = token; true },
        )
        advanceUntilIdle()
        assertTrue("the dispatch attempted the claim", bargeIn.claimedCount >= 1)
        assertTrue("the claim was refused", !bargeIn.claimAccepted)
        val token = settledToken ?: error("the dispatch carried no token")
        engine.settleInvocation(token)
        advanceUntilIdle()
        assertEquals(
            "the refused claim's settlement releases nothing",
            0,
            bargeIn.unclaimedReleases.size,
        )
        engine.stop()
        advanceUntilIdle()
    }
}
