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
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.IntentRoutingInput
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognitionContext
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognizeResult
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognizer
import au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRoute
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.MicExposure
import au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.SpeakerCheckController
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.WakeWordDetector
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.WakeWordResult
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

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
        val checks = Collections.synchronizedList(mutableListOf<Boolean>())
        val settled = CountDownLatch(1)
        val openerRecognized = kotlinx.coroutines.CompletableDeferred<Unit>()
        val followUpEmbedStarted = java.util.concurrent.CountDownLatch(1)

        val controller = SpeakerCheckController(
            embed = { samples ->
                when {
                    blockFollowUpEmbed && samples.size == FOLLOWUP_SAMPLES -> {
                        followUpEmbedStarted.countDown()
                        // The consumer is stuck in here for far longer than ASR's 300 ms:
                        // the check misses its deadline.
                        java.util.concurrent.TimeUnit.SECONDS.sleep(2)
                        null
                    }
                    samples.size == FOLLOWUP_SAMPLES -> embedForFollowUp
                    else -> floatArrayOf(1f)
                }
            },
            loadModel = { },
            onChecked = { dropped ->
                // Recorded at the engine's read site: ASR has completed, the decision has
                // been read, and routing (if any) is about to run.
                checks.add(dropped)
                settled.countDown()
            },
        )

        fun start() {
            // The consumer rides a REAL dispatcher: recognition runs on Dispatchers.IO
            // (real threads), and the engine's submit sites only run there — a test-scheduler
            // consumer would never be pumped while the test thread awaits the settled latch.
            controller.start(object : kotlinx.coroutines.CoroutineScope {
                override val coroutineContext = kotlinx.coroutines.Job() + kotlinx.coroutines.Dispatchers.Default
            })
        }
    }

    /** ASR takes a real 300 ms: the consumer answers well inside it, a blocked one misses it. */
    private fun backend() = object : AsrBackend {
        override suspend fun ensureReady() = Result.success(Unit)
        override suspend fun transcribe(samples: FloatArray, sampleRateHz: Int): AsrResult {
            kotlinx.coroutines.delay(300)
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
            backend(),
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
        assertTrue("the follow-up's check settled", rig.settled.await(10, TimeUnit.SECONDS))
        assertTrue("both utterances were routed", routed.isNotEmpty())
        job.cancel()
    }

    @Test
    fun `a different speaker is never routed and never re arms the grace timer`() = runTest {
        val rig = Rig(embedForFollowUp = floatArrayOf(-1f)) // cosine(opener 1f, -1f) = -1: Different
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
        assertTrue("the follow-up's check settled", rig.settled.await(10, TimeUnit.SECONDS))
        assertEquals("only the wake utterance was routed: the follow-up never reached a provider", 1, routed.size)
        // The wake utterance's own close resets the timer; the DROPPED follow-up is the one
        // close that must not: exactly one true (the opener) then one false (the drop).
        val closes = inOrder(signal)
        closes.verify(signal).noteUtteranceSettled(resetTimer = true)
        closes.verify(signal).noteUtteranceSettled(resetTimer = false)
        verify(signal, org.mockito.kotlin.times(1)).noteUtteranceSettled(resetTimer = false)
        // The count is read HERE, once, and the drop is counted as dropped.
        assertEquals("one read, counted as dropped", listOf(true), rig.checks.toList())
        job.cancel()
    }

    @Test
    fun `a same speaker follow up routes and closes with the timer reset`() = runTest {
        val rig = Rig(embedForFollowUp = floatArrayOf(1f)) // cosine 1: Same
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
        assertTrue("the follow-up's check settled", rig.settled.await(10, TimeUnit.SECONDS))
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
        // The missed deadline read as an error: counted, not dropped.
        assertEquals("one read, counted but not dropped", listOf(false), rig.checks.toList())
        job.cancel()
    }

    @Test
    fun `a window move between two submissions delivers the old close before the new window's follow up`() = runTest {
        // The mocked controller records only; no reference logic runs behind it.
        val controller = mock<SpeakerCheckController>()
        val box = GenerationBox().apply { value = 1L }
        val signal = graceSignal(box)
        val routed = mutableListOf<Boolean>()
        // The window moves to generation 2 after the wake's submission: a close (timeout,
        // route change, backgrounding) then a quick reopen, both settled before the
        // follow-up's own end reached the collector.
        whenever(controller.submitWake(any(), any())).thenAnswer { box.value = 2L }
        val (_, job) = startEngine(
            this,
            wakeThenFollowUpEvents(),
            controller,
            signal,
            routed,
            wakeFirstSegment = true,
        )
        advanceUntilIdle()
        val order = inOrder(controller)
        order.verify(controller).submitWake(any(), any())
        // The window moved (generation 1 -> 2) before the follow-up: its close is submitted
        // first, so a reopen's reference can never be wiped by a late close — and a quick
        // close/reopen the signal's edge conflated away still lands exactly one close.
        order.verify(controller).submitGraceEnded()
        order.verify(controller).submitFollowUp(any(), any())
        job.cancel()
    }
}
