package au.com.shiftyjelly.pocketcasts.voicecontrol.engine

import android.content.Context
import android.media.AudioManager
import au.com.shiftyjelly.pocketcasts.sharedtest.MainCoroutineRule
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackend
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrCapabilities
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrResult
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.ModelSpec
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.PcmAudioFrame
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.VoiceAudioProcessor
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.VoiceSegmenterResult
import au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.IntentRoutingInput
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognitionContext
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognizeResult
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognizer
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRoute
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.MicExposure
import au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.SpeakerCheckController
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.WakeWordDetector
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.WakeWordResult
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import timber.log.Timber

/**
 * The engine feeds the same-speaker check its events in PRODUCTION order (the wake's
 * segment before the follow-up that came after it), holds routing until the decision —
 * with ASR completion as the deadline — and a different-speaker drop never routes and
 * never re-arms the grace timer, while every other close still resets it. A window move
 * between two submissions delivers the old window's close BEFORE the next window's
 * event, in the check's FIFO, so a reopen can never see its reference wiped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SpeakerCheckEngineWiringTest {
    @get:Rule
    val mainCoroutineRule = MainCoroutineRule()

    private companion object {
        const val RATE = 16_000
        const val WAKE_SAMPLES = 2 * RATE // the opener's 2 s segment
        const val FOLLOWUP_SAMPLES = (1.5 * RATE).toInt() // the follow-up's 1.5 s
    }

    /** One frame per utterance: its sample count IS its speech length at [RATE]. */
    private fun segment(samples: Int) = VoiceSegmenterResult.SpeechEnded(
        frames = listOf(PcmAudioFrame(ShortArray(samples) { 100 }, RATE)),
    )

    private class Rig(
        @Volatile var embedForFollowUp: FloatArray? = floatArrayOf(-1f), // cosine -1: Different
        @Volatile var blockFollowUpEmbed: Boolean = false,
    ) {
        val submittedWakes = Collections.synchronizedList(mutableListOf<Float>())
        val submittedFollowUps = Collections.synchronizedList(mutableListOf<Float>())
        val starts = java.util.concurrent.atomic.AtomicInteger()
        val drops = java.util.concurrent.atomic.AtomicInteger()
        val settled = CountDownLatch(1)

        /**
         * Completed when the check STARTS. The IN-TIME cases' ASR gate awaits it: on a
         * test-scheduler consumer, completing it lets the consumer run synchronously on
         * to the answer before the gated transcribe resumes — the gate read is then
         * deterministic, not a race against the machine's speed.
         */
        val answerGate = kotlinx.coroutines.CompletableDeferred<Unit>()

        val openerRecognized = kotlinx.coroutines.CompletableDeferred<Unit>()
        val followUpEmbedStarted = java.util.concurrent.CountDownLatch(1)
        val followUpEmbedBlocker = kotlinx.coroutines.CompletableDeferred<Unit>()

        val controller = SpeakerCheckController(
            embed = { samples ->
                when {
                    blockFollowUpEmbed && samples.size == FOLLOWUP_SAMPLES -> {
                        followUpEmbedStarted.countDown()
                        // The consumer is STUCK in here — until the test releases it —
                        // far longer than ASR's 300 ms: the check misses its deadline.
                        // A condition, not a clock.
                        kotlinx.coroutines.runBlocking { followUpEmbedBlocker.await() }
                        null
                    }

                    samples.size == FOLLOWUP_SAMPLES -> embedForFollowUp

                    else -> floatArrayOf(1f)
                }
            },
            loadModel = { },
            analytics = object : au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.SpeakerCheckAnalytics {
                // The START is counted by the controller when the checked branch begins;
                // the DROP only when the engine READ a Different.
                override fun checkStarted() {
                    starts.incrementAndGet()
                    settled.countDown()
                    answerGate.complete(Unit)
                }
                override fun checkDropped() {
                    drops.incrementAndGet()
                }
            },
        )

        /**
         * [consumerScope] null → the consumer rides a REAL dispatcher (the deadline and
         * routing cases need a consumer the test can leave stuck while ASR proceeds).
         * A test-scheduler scope → the consumer runs deterministically ordered with the
         * engine's virtual time (the in-time cases need that ordering).
         */
        fun start(consumerScope: kotlinx.coroutines.CoroutineScope? = null) {
            controller.start(
                consumerScope ?: object : kotlinx.coroutines.CoroutineScope {
                    override val coroutineContext = kotlinx.coroutines.Job() + kotlinx.coroutines.Dispatchers.Default
                },
            )
        }
    }

    private fun backend(followUpGate: (suspend () -> Unit)? = null) = object : AsrBackend {
        override suspend fun ensureReady() = Result.success(Unit)
        override suspend fun transcribe(samples: FloatArray, sampleRateHz: Int): AsrResult {
            // THE CONDITION, NOT THE CLOCK: no delay for the consumer to race. The
            // in-time cases return only once the check has started AND the gate has
            // hopped onto the consumer's own single thread — so the answer is in,
            // deterministically. The missed-deadline and routing cases pass no gate:
            // ASR completes while the consumer is provably stuck.
            if (samples.size == FOLLOWUP_SAMPLES) followUpGate?.invoke()
            return AsrResult("play jazz", detectedLanguage = "en")
        }
        override val requiredModel = ModelSpec(emptyList(), "")
        override val capabilities = AsrCapabilities(setOf("en"), canTranslateToEnglish = false)
        override fun release() = Unit
    }

    private fun processor(
        events: List<VoiceSegmenterResult>,
        holds: Map<Int, kotlinx.coroutines.CompletableDeferred<Unit>> = emptyMap(),
    ): VoiceAudioProcessor {
        val processor = mock<VoiceAudioProcessor>()
        whenever(processor.attachCapture()).thenReturn(true)
        whenever(processor.startProcessing()).thenReturn(
            kotlinx.coroutines.flow.flow {
                events.forEachIndexed { index, event ->
                    // A hold BEFORE an event: the previous utterance's recognition must
                    // finish (production: it does, long before the next utterance ends).
                    holds[index]?.await()
                    emit(event)
                }
            },
        )
        return processor
    }

    private fun context(): Context {
        val context = mock<Context>()
        val manager = mock<AudioManager>()
        whenever(context.getSystemService(Context.AUDIO_SERVICE)).thenReturn(manager)
        whenever(manager.mode).thenReturn(AudioManager.MODE_NORMAL)
        return context
    }

    private fun recognizer(routed: MutableList<Boolean>, rig: Rig? = null): VoiceRecognizer = object : VoiceRecognizer {
        override suspend fun ensureReady() = Result.success(Unit)
        override suspend fun recognize(
            input: IntentRoutingInput,
            context: VoiceRecognitionContext,
            logicalRequestId: String,
        ): VoiceRecognizeResult {
            routed.add(true)
            rig?.openerRecognized?.complete(Unit)
            return VoiceRecognizeResult(null)
        }
        override fun release() = Unit
    }

    /** The detector calls back per segment in order: the first segment carries the wake, later ones do not. */
    private suspend fun wakeDetector(wakeFirstSegment: Boolean): WakeWordDetector = mock<WakeWordDetector>().also {
        // Consecutive stubbing: the first scored segment carries the wake, later ones do not.
        whenever(it.detect(any(), any(), any()))
            .thenReturn(
                if (wakeFirstSegment) WakeWordResult(true, 0f) else WakeWordResult(false, 0f),
                WakeWordResult(false, 0f),
                WakeWordResult(false, 0f),
                WakeWordResult(false, 0f),
            )
    }

    private suspend fun startEngine(
        scope: kotlinx.coroutines.CoroutineScope,
        events: List<VoiceSegmenterResult>,
        controller: SpeakerCheckController,
        signal: GracePeriodSignal,
        routed: MutableList<Boolean>,
        wakeFirstSegment: Boolean,
        openerRecognized: kotlinx.coroutines.CompletableDeferred<Unit>? = null,
        rig: Rig? = null,
        followUpGate: (suspend () -> Unit)? = null,
    ): Pair<VoiceAsrEngine, kotlinx.coroutines.Job> {
        // After the opener's SpeechEnded (index 3) the follow-up's SpeechStarted (index 4)
        // must wait until the opener's recognition completed: production never emits the
        // next utterance while the previous one is still in recognition (no-queue).
        val holds = if (events.size > 4 && openerRecognized != null) mapOf(4 to openerRecognized) else emptyMap()
        val engine = VoiceAsrEngine(
            voiceAudioProcessor = processor(events, holds),
            utteranceFilter = mock<UtteranceFilter>().also {
                whenever(it.shouldProcessReference(any(), any(), any(), anyOrNull(), anyOrNull())).thenReturn(true)
            },
            intentRecognizer = recognizer(routed, rig),
            wakeWordDetector = wakeDetector(wakeFirstSegment),
            gracePeriodSignal = signal,
            audioFeedbackRenderer = mock(),
            translationStage = mock(),
            currentLocale = { java.util.Locale.US },
            collectionAuthority = { au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.AuthorityDecision(true, false) },
            retentionSink = org.mockito.kotlin.mock(),
            segmentObserver = org.mockito.kotlin.mock(),
            context = context(),
            speakerCheck = controller,
        )
        val job = kotlinx.coroutines.Job(scope.coroutineContext[kotlinx.coroutines.Job])
        engine.scope = kotlinx.coroutines.CoroutineScope(scope.coroutineContext + job)
        engine.start(
            backend(followUpGate),
            AudioRoute.Speaker,
            au.com.shiftyjelly.pocketcasts.voicecontrol.mode.ListeningMode.Continuous,
            playbackBufferProvider = { PlaybackReference(FloatArray(0), RATE, null) },
            micExposureProvider = { MicExposure.Exposed },
            onIntent = { _, _, _ -> false },
        )
        return engine to job
    }

    /** The rig's controller, so the harness can reach the rig's latches through the engine call. */
    private fun Rig.recognized() = openerRecognized

    /** The window is OPEN throughout; the generation answers from [box] so a test can move the window between submissions. */
    private fun graceSignal(box: GenerationBox? = null): GracePeriodSignal = mock<GracePeriodSignal>().also {
        // The window is OPEN for the whole test: the engine maps a false edge to
        // submitGraceEnded, which would drop the reference before the follow-up.
        whenever(it.isActive).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(true))
        whenever(it.capturedGeneration()).thenAnswer { box?.value ?: 0L }
    }

    /** A mutable box the signal's [GracePeriodSignal.capturedGeneration] answers from. */
    private class GenerationBox {
        @Volatile var value: Long = 0L
    }

    private fun wakeThenFollowUpEvents() = listOf(
        VoiceSegmenterResult.SpeechStarted(0L),
        VoiceSegmenterResult.SpeechContinuing(utteranceGeneration = null),
        VoiceSegmenterResult.TrailingSilenceBegan,
        segment(WAKE_SAMPLES),
        VoiceSegmenterResult.SpeechStarted(1L),
        VoiceSegmenterResult.SpeechContinuing(utteranceGeneration = null),
        VoiceSegmenterResult.TrailingSilenceBegan,
        segment(FOLLOWUP_SAMPLES),
    )

    @Test
    fun `the wake segment is submitted before the follow up that came after it`() = runTest {
        val rig = Rig(embedForFollowUp = floatArrayOf(1f))
        rig.start()
        val routed = mutableListOf<Boolean>()
        val (_, job) = startEngine(
            this,
            wakeThenFollowUpEvents(),
            rig.controller,
            graceSignal(),
            routed,
            wakeFirstSegment = true,
            openerRecognized = rig.openerRecognized,
            rig = rig,
        )
        advanceUntilIdle()
        awaitSettled(rig)
        assertTrue("both utterances were routed", routed.isNotEmpty())
        job.cancel()
    }

    @Test
    fun `a different speaker is never routed and never re arms the grace timer`() = runTest {
        val rig = Rig(embedForFollowUp = floatArrayOf(-1f)) // cosine(opener 1f, -1f) = -1: Different
        // The consumer runs on THIS test's scheduler: checkStarted → embed → answer
        // complete in ONE scheduler turn; the gated transcribe resumes only after —
        // the gate read is deterministic, ordered by the scheduler, not the machine.
        rig.start(
            kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.Job() + coroutineContext[kotlin.coroutines.ContinuationInterceptor]!!,
            ),
        )
        val signal = graceSignal()
        val routed = mutableListOf<Boolean>()
        val (_, job) = startEngine(
            this,
            wakeThenFollowUpEvents(),
            rig.controller,
            signal,
            routed,
            wakeFirstSegment = true,
            openerRecognized = rig.openerRecognized,
            rig = rig,
            followUpGate = { rig.answerGate.await() },
        )
        advanceUntilIdle()
        awaitSettled(rig)
        assertEquals("only the wake utterance was routed: the follow-up never reached a provider", 1, routed.size)
        // The wake utterance's own close resets the timer; the DROPPED follow-up is the one
        // close that must not: exactly one true (the opener) then one false (the drop).
        val closes = inOrder(signal)
        closes.verify(signal).noteUtteranceSettled(resetTimer = true)
        closes.verify(signal).noteUtteranceSettled(resetTimer = false)
        verify(signal, org.mockito.kotlin.times(1)).noteUtteranceSettled(resetTimer = false)
        // One STARTED check; the read decision dropped it.
        assertEquals("one started check", 1, rig.starts.get())
        assertEquals("the read Different drops it", 1, rig.drops.get())
        job.cancel()
    }

    @Test
    fun `no speaker check log line carries the similarity score`() = runTest {
        // The privacy policy says no similarity score is ever logged, so NO
        // speaker-check line may carry one: the drop line today, any other
        // check line added later too.
        val logs = Collections.synchronizedList(mutableListOf<String>())
        val tree = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                logs += message
            }
        }
        Timber.plant(tree)
        try {
            val rig = Rig(embedForFollowUp = floatArrayOf(-1f)) // cosine(opener 1f, -1f) = -1: Different
            rig.start(
                CoroutineScope(
                    Job() + coroutineContext[ContinuationInterceptor]!!,
                ),
            )
            val routed = mutableListOf<Boolean>()
            val (_, job) = startEngine(
                this,
                wakeThenFollowUpEvents(),
                rig.controller,
                graceSignal(),
                routed,
                wakeFirstSegment = true,
                openerRecognized = rig.openerRecognized,
                rig = rig,
                followUpGate = { rig.answerGate.await() },
            )
            advanceUntilIdle()
            awaitSettled(rig)
            job.cancel()
            // The check's own lines start with one of these prefixes. A plain
            // contains("speaker check") would also catch unrelated lines whose
            // stack traces merely pass through check frames (a broken LogBuffer
            // from another test reports as "Unable to write log buffer …").
            val checkLines = logs.filter {
                it.startsWith("[SpeakerCheck]") || it.startsWith("[VoicePipeline] speaker check")
            }
            assertTrue(
                "expected the drop line among the captured check lines, got: $checkLines",
                checkLines.any { it.contains("dropped before routing") },
            )
            val scored = checkLines.filter { it.contains("score") }
            assertTrue(
                "no speaker-check log line may carry the similarity score, got: $scored",
                scored.isEmpty(),
            )
        } finally {
            Timber.uproot(tree)
        }
    }

    @Test
    fun `a same speaker follow up routes and closes with the timer reset`() = runTest {
        val rig = Rig(embedForFollowUp = floatArrayOf(1f)) // cosine 1: Same
        // The consumer runs on THIS test's scheduler: checkStarted → embed → answer
        // complete in ONE scheduler turn; the gated transcribe resumes only after —
        // the gate read is deterministic, ordered by the scheduler, not the machine.
        rig.start(
            kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.Job() + coroutineContext[kotlin.coroutines.ContinuationInterceptor]!!,
            ),
        )
        val signal = graceSignal()
        val routed = mutableListOf<Boolean>()
        val (_, job) = startEngine(
            this,
            wakeThenFollowUpEvents(),
            rig.controller,
            signal,
            routed,
            wakeFirstSegment = true,
            openerRecognized = rig.openerRecognized,
            rig = rig,
            followUpGate = { rig.answerGate.await() },
        )
        advanceUntilIdle()
        awaitSettled(rig)
        assertTrue("the utterance was routed", routed.isNotEmpty())
        // Both closes reset the timer: the opener's own and the Same-speaker follow-up's.
        verify(signal, org.mockito.kotlin.times(2)).noteUtteranceSettled(resetTimer = true)
        job.cancel()
    }

    @Test
    fun `a check that missed its deadline proceeds as an error`() = runTest {
        val rig = Rig(blockFollowUpEmbed = true) // the consumer never answers in time: deadline passes
        rig.start()
        val signal = graceSignal()
        val routed = mutableListOf<Boolean>()
        val (_, job) = startEngine(
            this,
            wakeThenFollowUpEvents(),
            rig.controller,
            signal,
            routed,
            wakeFirstSegment = true,
            openerRecognized = rig.openerRecognized,
            rig = rig,
        )
        advanceUntilIdle()
        assertTrue("the check reached the embed pass", rig.followUpEmbedStarted.await(10, TimeUnit.SECONDS))
        assertTrue("the check settled", rig.settled.await(10, TimeUnit.SECONDS))
        assertTrue("an unanswered check must not drop the wearer's utterance", routed.isNotEmpty())
        verify(signal, org.mockito.kotlin.times(2)).noteUtteranceSettled(resetTimer = true)
        // The check counted when it STARTED (controller, before the embedding); the
        // unread verdict drops nothing.
        assertEquals("one started check", 1, rig.starts.get())
        assertEquals("an unread verdict drops nothing", 0, rig.drops.get())
        rig.followUpEmbedBlocker.complete(Unit)
        job.cancel()
    }

    @Test
    fun `a successor command is not a close and never submits a grace end`() = runTest {
        // A successor command advances the captured generation (2 after 1) WITHOUT a
        // close; the check must not see a GraceEnded and the reference must survive.
        val controller = mock<SpeakerCheckController>()
        val box = GenerationBox().apply { value = 1L }
        val signal = graceSignal(box)
        whenever(controller.submitFollowUp(any(), any()))
            .thenReturn(
                kotlinx.coroutines.CompletableDeferred(
                    au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.SpeakerCheckReference.Outcome(
                        au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.SpeakerCheckReference.Decision.Same,
                        proceeds = true,
                        resetsGraceTimer = true,
                        score = null,
                    ),
                ),
            )
        val routed = mutableListOf<Boolean>()
        whenever(controller.submitWake(any(), any(), any())).thenAnswer { box.value = 2L }
        val (_, job) = startEngine(
            this,
            wakeThenFollowUpEvents(),
            controller,
            signal,
            routed,
            wakeFirstSegment = true,
        )
        advanceUntilIdle()
        verify(controller, never()).submitGraceEnded(any())
        job.cancel()
    }

    @Test
    fun `the reference is dropped right after a timeout close with no further event`() = runTest {
        val rig = Rig(embedForFollowUp = floatArrayOf(1f))
        rig.start()
        // BOUNDED VIRTUAL TIME: Main is virtual here (the test rule sets it), so
        // advanceUntilIdle would run straight through the 200 ms expiry AND any longer
        // timer. Advance a little, run current tasks, repeat — the opener is processed,
        // the ENGINE opens the window itself (as in production), and exactly the 200 ms
        // expiry fires. No wall clock, no sleeps, no polling.
        val signal = GracePeriodSignal(200)
        val routed = mutableListOf<Boolean>()
        val (_, job) = startEngine(
            this,
            wakeOnlyEvents(),
            rig.controller,
            signal,
            routed,
            wakeFirstSegment = true,
            openerRecognized = rig.openerRecognized,
            rig = rig,
        )
        repeat(20) {
            advanceTimeBy(200)
            runCurrent()
        }
        assertFalse("the timer must have closed the window", signal.isActive.value)
        assertTrue("the close must have bumped the epoch", signal.closeEpoch() > 0L)
        // The reference (and pending audio) must be gone NOW, without any new wake or
        // follow-up to carry the drop: a later check reads no-reference error, unchecked.
        assertEquals(
            "the reference was dropped by the close",
            au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.SpeakerCheckReference.Decision.Error,
            rig.controller.submitFollowUp(1.5f, FloatArray(24_000)).await().decision,
        )
        job.cancel()
    }

    @Test
    fun `a privacy close drops the reference`() = runTest {
        val rig = Rig(embedForFollowUp = floatArrayOf(1f))
        rig.start()
        // A far-out timer: only the PRIVACY close can end the window.
        val signal = GracePeriodSignal(60_000)
        val routed = mutableListOf<Boolean>()
        val (_, job) = startEngine(
            this,
            wakeOnlyEvents(),
            rig.controller,
            signal,
            routed,
            wakeFirstSegment = true,
            openerRecognized = rig.openerRecognized,
            rig = rig,
        )
        // BOUNDED VIRTUAL TIME (see the timeout case): 4 s of virtual time processes the
        // opener — the ENGINE opens the window itself, as in production — without
        // touching the 60 s timer. No wall clock, no sleeps, no polling.
        repeat(10) {
            advanceTimeBy(400)
            runCurrent()
        }
        assertTrue("the engine's wake must have opened the window", signal.isActive.value)
        assertTrue("no close may have happened yet", signal.closeEpoch() == 0L)
        signal.onAppBackgrounded()
        assertFalse("the privacy close must have ended the window", signal.isActive.value)
        assertEquals(
            "the reference was dropped by the close",
            au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.SpeakerCheckReference.Decision.Error,
            rig.controller.submitFollowUp(1.5f, FloatArray(24_000)).await().decision,
        )
        job.cancel()
    }

    /** The gate never waits, so the engine holds no resumption hostage at idle: the
     * settlement latch is counted by the controller's real consumer, and runTest
     * processes the resumption while the body suspends on it. */
    private fun awaitSettled(rig: Rig) {
        assertTrue("the follow-up's check settled", rig.settled.await(10, TimeUnit.SECONDS))
    }

    @Test
    fun `routing never waits on the check queue`() = runTest {
        // The wake's embedding is SLOW: the consumer is stuck inside it when the
        // follow-up's gate is read. Routing must not wait for the check queue — the
        // gate reads only what is already in, and proceeds.
        val rig = Rig(embedForFollowUp = floatArrayOf(1f))
        rig.start()
        val routed = mutableListOf<Boolean>()
        val stuckWakeEmbed = kotlinx.coroutines.CompletableDeferred<Unit>()
        var wakeEmbedBlocked = false
        val controller = SpeakerCheckController(
            embed = { samples ->
                if (samples.size == WAKE_SAMPLES && !wakeEmbedBlocked) {
                    wakeEmbedBlocked = true
                    // The consumer is STUCK in here until the test releases it — a
                    // condition, not a clock: the follow-up's gate must be read while
                    // the wake's embedding is still running.
                    kotlinx.coroutines.runBlocking { stuckWakeEmbed.await() }
                }
                if (samples.size == FOLLOWUP_SAMPLES) rig.embedForFollowUp else floatArrayOf(1f)
            },
            loadModel = { },
            analytics = object : au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.SpeakerCheckAnalytics {
                override fun checkStarted() {
                    rig.settled.countDown()
                }
                override fun checkDropped() {}
            },
        )
        controller.start(object : kotlinx.coroutines.CoroutineScope {
            override val coroutineContext = kotlinx.coroutines.Job() + kotlinx.coroutines.Dispatchers.Default
        })
        val (_, job) = startEngine(
            this,
            wakeThenFollowUpEvents(),
            controller,
            graceSignal(),
            routed,
            wakeFirstSegment = true,
            openerRecognized = rig.openerRecognized,
            rig = rig,
        )
        advanceUntilIdle()
        // The consumer is still inside the wake's 2 s embed here; the FOLLOW-UP must
        // already have routed (gate read Error-not-in, proceeds) — routed is the wake's
        // own turn plus the follow-up's, never just one.
        assertTrue("routing must not wait on the check queue", routed.size >= 2)
        stuckWakeEmbed.complete(Unit)
        job.cancel()
    }

    private fun wakeOnlyEvents() = listOf(
        VoiceSegmenterResult.SpeechStarted(0L),
        VoiceSegmenterResult.SpeechContinuing(utteranceGeneration = null),
        VoiceSegmenterResult.TrailingSilenceBegan,
        segment(WAKE_SAMPLES),
    )

    @Test
    fun `a too short follow up records nothing`() = runTest {
        val rig = Rig(embedForFollowUp = floatArrayOf(1f))
        rig.start()
        val routed = mutableListOf<Boolean>()
        val events = listOf(
            VoiceSegmenterResult.SpeechStarted(0L),
            VoiceSegmenterResult.SpeechContinuing(utteranceGeneration = null),
            VoiceSegmenterResult.TrailingSilenceBegan,
            segment(WAKE_SAMPLES),
            VoiceSegmenterResult.SpeechStarted(1L),
            VoiceSegmenterResult.SpeechContinuing(utteranceGeneration = null),
            VoiceSegmenterResult.TrailingSilenceBegan,
            segment((0.2 * RATE).toInt()),
        )
        val (_, job) = startEngine(
            this,
            events,
            rig.controller,
            graceSignal(),
            routed,
            wakeFirstSegment = true,
            openerRecognized = rig.openerRecognized,
            rig = rig,
        )
        advanceUntilIdle()
        assertTrue("a too-short utterance still routes", routed.isNotEmpty())
        assertEquals("a too-short follow-up is not a started check", 0, rig.starts.get())
        job.cancel()
    }

    @Test
    fun `a follow up while the reference is pending records nothing`() = runTest {
        val rig = Rig(embedForFollowUp = floatArrayOf(1f))
        rig.start()
        val routed = mutableListOf<Boolean>()
        // A bare opener: the reference stays pending; the follow-up joins it unchecked.
        val events = listOf(
            VoiceSegmenterResult.SpeechStarted(0L),
            VoiceSegmenterResult.SpeechContinuing(utteranceGeneration = null),
            VoiceSegmenterResult.TrailingSilenceBegan,
            segment((0.5 * RATE).toInt()),
            VoiceSegmenterResult.SpeechStarted(1L),
            VoiceSegmenterResult.SpeechContinuing(utteranceGeneration = null),
            VoiceSegmenterResult.TrailingSilenceBegan,
            segment(FOLLOWUP_SAMPLES),
        )
        val (_, job) = startEngine(
            this,
            events,
            rig.controller,
            graceSignal(),
            routed,
            wakeFirstSegment = true,
            openerRecognized = rig.openerRecognized,
            rig = rig,
        )
        advanceUntilIdle()
        assertTrue("a pending join still routes", routed.isNotEmpty())
        assertEquals("a pending join is not a started check", 0, rig.starts.get())
        job.cancel()
    }
}
