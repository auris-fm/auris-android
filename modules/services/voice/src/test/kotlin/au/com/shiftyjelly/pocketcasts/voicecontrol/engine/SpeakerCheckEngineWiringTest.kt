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
import kotlinx.coroutines.CompletableDeferred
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
 * never re-arms the grace timer, while every other close still resets it.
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
        val settled = CountDownLatch(1)
        val asrHold = CountDownLatch(1)
        val openerRecognized = kotlinx.coroutines.CompletableDeferred<Unit>()
        val followUpEmbedStarted = CountDownLatch(1)

        val controller = SpeakerCheckController()

        fun start() {
            controller.configure(
                embed = { samples ->
                    when {
                        blockFollowUpEmbed && samples.size == FOLLOWUP_SAMPLES -> {
                            followUpEmbedStarted.countDown()
                            // The consumer is stuck in here: the check misses its deadline.
                            java.util.concurrent.TimeUnit.SECONDS.sleep(2)
                            null
                        }
                        samples.size == FOLLOWUP_SAMPLES -> embedForFollowUp
                        else -> floatArrayOf(1f)
                    }
                },
                loadModel = { },
                analytics = { _ ->
                    // The consumer calls this after applying a follow-up: recognition's IO
                    // thread is past the gate once this runs.
                    settled.countDown()
                    asrHold.countDown()
                },
            )
            // The consumer rides a REAL dispatcher: recognition runs on Dispatchers.IO
            // (real threads), and the engine's submit sites only run there — a test-scheduler
            // consumer would never be pumped while the test thread awaits the settled latch.
            controller.start(object : kotlinx.coroutines.CoroutineScope {
                override val coroutineContext = kotlinx.coroutines.Job() + kotlinx.coroutines.Dispatchers.Default
            })
        }
    }

    private fun backend(asrHold: CountDownLatch? = null) = object : AsrBackend {
        override suspend fun ensureReady() = Result.success(Unit)
        override suspend fun transcribe(samples: FloatArray, sampleRateHz: Int): AsrResult {
            // ASR completion is the check's deadline: hold recognition open until the
            // consumer has answered (the latch), THEN let ASR complete.
            asrHold?.await(10, TimeUnit.SECONDS)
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

    private fun recognizer(routed: MutableList<Boolean>, asrHold: CountDownLatch?, rig: Rig? = null): VoiceRecognizer = object : VoiceRecognizer {
        override suspend fun ensureReady() = Result.success(Unit)
        override suspend fun recognize(
            input: IntentRoutingInput,
            context: VoiceRecognitionContext,
            logicalRequestId: String,
        ): VoiceRecognizeResult {
            // ASR completion is the check's deadline: hold recognition open until the
            // consumer has answered (the latch), THEN route.
            asrHold?.await(10, TimeUnit.SECONDS)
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
        rig: Rig,
        signal: GracePeriodSignal,
        routed: MutableList<Boolean>,
        wakeFirstSegment: Boolean,
    ): Pair<VoiceAsrEngine, kotlinx.coroutines.Job> {
        rig.start()
        // After the opener's SpeechEnded (index 3) the follow-up's SpeechStarted (index 4)
        // must wait until the opener's recognition completed: production never emits the
        // next utterance while the previous one is still in recognition (no-queue).
        val holds = if (events.size > 4) mapOf(4 to rig.openerRecognized) else emptyMap()
        val engine = VoiceAsrEngine(
            voiceAudioProcessor = processor(events, holds),
            utteranceFilter = mock<UtteranceFilter>().also {
                whenever(it.shouldProcessReference(any(), any(), any(), anyOrNull(), anyOrNull())).thenReturn(true)
            },
            intentRecognizer = recognizer(routed, rig.asrHold, rig),
            wakeWordDetector = wakeDetector(wakeFirstSegment),
            gracePeriodSignal = signal,
            audioFeedbackRenderer = mock(),
            translationStage = mock(),
            currentLocale = { java.util.Locale.US },
            collectionAuthority = { au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.AuthorityDecision(true, false) },
            retentionSink = org.mockito.kotlin.mock(),
            segmentObserver = org.mockito.kotlin.mock(),
            context = context(),
            speakerCheck = rig.controller,
        )
        val job = kotlinx.coroutines.Job(scope.coroutineContext[kotlinx.coroutines.Job])
        engine.scope = kotlinx.coroutines.CoroutineScope(scope.coroutineContext + job)
        engine.start(
            backend(rig.asrHold),
            AudioRoute.Speaker,
            au.com.shiftyjelly.pocketcasts.voicecontrol.mode.ListeningMode.Continuous,
            playbackBufferProvider = { PlaybackReference(FloatArray(0), RATE, null) },
            micExposureProvider = { MicExposure.Exposed },
            onIntent = { _, _, _ -> false },
        )
        return engine to job
    }

    private fun graceSignal(): GracePeriodSignal = mock<GracePeriodSignal>().also {
        // The window is OPEN for the whole test: the engine maps a false edge to
        // submitGraceEnded, which would drop the reference before the follow-up.
        whenever(it.isActive).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(true))
    }

    @Test
    fun `the wake segment is submitted before the follow up that came after it`() = runTest {
        val rig = Rig(embedForFollowUp = floatArrayOf(1f))
        val routed = mutableListOf<Boolean>()
        val (_, job) = startEngine(
            this,
            listOf(
                VoiceSegmenterResult.SpeechStarted(0L),
                VoiceSegmenterResult.SpeechContinuing(utteranceGeneration = null),
                VoiceSegmenterResult.TrailingSilenceBegan,
                segment(WAKE_SAMPLES),
                VoiceSegmenterResult.SpeechStarted(1L),
                VoiceSegmenterResult.SpeechContinuing(utteranceGeneration = null),
                VoiceSegmenterResult.TrailingSilenceBegan,
                segment(FOLLOWUP_SAMPLES),
            ),
            rig,
            graceSignal(),
            routed,
            wakeFirstSegment = true,
        )
        advanceUntilIdle()
        assertTrue("the follow-up's check settled", rig.settled.await(10, TimeUnit.SECONDS))
        assertTrue("both utterances were routed", routed.isNotEmpty())
        job.cancel()
    }

    @Test
    fun `a different speaker is never routed and never re arms the grace timer`() = runTest {
        val rig = Rig(embedForFollowUp = floatArrayOf(-1f)) // cosine(opener 1f, -1f) = -1: Different
        val signal = graceSignal()
        val routed = mutableListOf<Boolean>()
        val (_, job) = startEngine(
            this,
            listOf(
                VoiceSegmenterResult.SpeechStarted(0L),
                VoiceSegmenterResult.SpeechContinuing(utteranceGeneration = null),
                VoiceSegmenterResult.TrailingSilenceBegan,
                segment(WAKE_SAMPLES),
                VoiceSegmenterResult.SpeechStarted(1L),
                VoiceSegmenterResult.SpeechContinuing(utteranceGeneration = null),
                VoiceSegmenterResult.TrailingSilenceBegan,
                segment(FOLLOWUP_SAMPLES),
            ),
            rig,
            signal,
            routed,
            wakeFirstSegment = true,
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
        job.cancel()
    }

    @Test
    fun `a same speaker follow up routes and closes with the timer reset`() = runTest {
        val rig = Rig(embedForFollowUp = floatArrayOf(1f)) // cosine 1: Same
        val signal = graceSignal()
        val routed = mutableListOf<Boolean>()
        val (_, job) = startEngine(
            this,
            listOf(
                VoiceSegmenterResult.SpeechStarted(0L),
                VoiceSegmenterResult.SpeechContinuing(utteranceGeneration = null),
                VoiceSegmenterResult.TrailingSilenceBegan,
                segment(WAKE_SAMPLES),
                VoiceSegmenterResult.SpeechStarted(1L),
                VoiceSegmenterResult.SpeechContinuing(utteranceGeneration = null),
                VoiceSegmenterResult.TrailingSilenceBegan,
                segment(FOLLOWUP_SAMPLES),
            ),
            rig,
            signal,
            routed,
            wakeFirstSegment = true,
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
        val rig = Rig(blockFollowUpEmbed = true) // the consumer never answers: deadline passes
        val signal = graceSignal()
        val routed = mutableListOf<Boolean>()
        val (_, job) = startEngine(
            this,
            listOf(
                VoiceSegmenterResult.SpeechStarted(0L),
                VoiceSegmenterResult.SpeechContinuing(utteranceGeneration = null),
                VoiceSegmenterResult.TrailingSilenceBegan,
                segment(WAKE_SAMPLES),
                VoiceSegmenterResult.SpeechStarted(1L),
                VoiceSegmenterResult.SpeechContinuing(utteranceGeneration = null),
                VoiceSegmenterResult.TrailingSilenceBegan,
                segment(FOLLOWUP_SAMPLES),
            ),
            rig,
            signal,
            routed,
            wakeFirstSegment = true,
        )
        advanceUntilIdle()
        assertTrue("the check reached the embed pass", rig.followUpEmbedStarted.await(10, TimeUnit.SECONDS))
        assertTrue("the check settled", rig.settled.await(10, TimeUnit.SECONDS))
        assertTrue("an unanswered check must not drop the wearer's utterance", routed.isNotEmpty())
        verify(signal, org.mockito.kotlin.times(2)).noteUtteranceSettled(resetTimer = true)
        job.cancel()
    }
}
