package au.com.shiftyjelly.pocketcasts.voicecontrol.engine

import android.content.Context
import android.media.AudioManager
import au.com.shiftyjelly.pocketcasts.repositories.cloud.EarlyConnectionOpener
import au.com.shiftyjelly.pocketcasts.repositories.cloud.SocketCloudTurnConnection
import au.com.shiftyjelly.pocketcasts.sharedtest.MainCoroutineRule
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackend
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrCapabilities
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrResult
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.ModelSpec
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.PcmAudioFrame
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.VoiceAudioProcessor
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.VoiceSegmenterResult
import au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.AudioFeedbackRenderer
import au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.EarconId
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal
import au.com.shiftyjelly.pocketcasts.voicecontrol.mode.ListeningMode
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.IntentRoutingInput
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognitionContext
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognizeResult
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognizer
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.EmptyPlaybackContextProvider
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRoute
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.MicExposure
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.WakeWordDetector
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.WakeWordResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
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
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Onboarding step 3 runs only the bundled wake-word stage (voice-control-core.md: the step-3
 * `ModelsReady` exception). A detection goes to the screen and the turn ends there — nothing to
 * recognition, routing or the cloud — and a miss is dropped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class WakeWordStageOnlyControlTest {
    @get:Rule
    val mainCoroutineRule = MainCoroutineRule()

    private val sampleRateHz = 16000
    private val samples = ShortArray(9600) { (it % 32768).toShort() }

    private class CountingDetector(var detected: Boolean) : WakeWordDetector {
        override val isReady = true
        override suspend fun detect(segment: FloatArray, sampleRateHz: Int, speechOnsetSample: Int): WakeWordResult = WakeWordResult(detected = detected, confidence = if (detected) 0.9f else 0.1f, completionSample = segment.size)

        override fun release() = Unit
    }

    private fun events() = listOf(
        VoiceSegmenterResult.SpeechStarted(0L),
        VoiceSegmenterResult.SpeechEnded(
            listOf(PcmAudioFrame(samples, sampleRateHz)),
            speechOnsetSample = 0,
        ),
    )

    private fun context(): Context {
        val context = mock<Context>()
        val manager = mock<AudioManager>()
        whenever(context.getSystemService(Context.AUDIO_SERVICE)).thenReturn(manager)
        whenever(manager.mode).thenReturn(AudioManager.MODE_NORMAL)
        return context
    }

    private fun recognizer(): VoiceRecognizer = object : VoiceRecognizer {
        override suspend fun ensureReady() = Result.success(Unit)
        override suspend fun recognize(
            input: IntentRoutingInput,
            context: VoiceRecognitionContext,
            logicalRequestId: String,
        ): VoiceRecognizeResult = VoiceRecognizeResult(null)
        override fun release() = Unit
    }

    private val transcriber = object : AsrBackend {
        var transcribeCalls = 0
        override suspend fun ensureReady() = Result.success(Unit)
        override suspend fun transcribe(samples: FloatArray, sampleRateHz: Int): AsrResult {
            transcribeCalls += 1
            return AsrResult("play jazz", detectedLanguage = "en")
        }
        override val requiredModel = ModelSpec(emptyList(), "")
        override val capabilities = AsrCapabilities(setOf("en"), canTranslateToEnglish = false)
        override fun release() = Unit
    }

    private class DialCounter {
        private val dials = java.util.concurrent.atomic.AtomicInteger()

        fun opener() = EarlyConnectionOpener(
            dispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
            open = { tag, _ ->
                dials.incrementAndGet()
                SocketCloudTurnConnection(ownerTag = tag, openedAtMs = 0L, onClose = {})
            },
            now = { 0L },
        )

        fun dialCount() = dials.get()
    }

    private fun buildEngine(
        detector: WakeWordDetector,
        grace: GracePeriodSignal,
        renderer: AudioFeedbackRenderer = mock(),
        opener: EarlyConnectionOpener? = null,
    ): VoiceAsrEngine = VoiceAsrEngine(
        voiceAudioProcessor = mock<VoiceAudioProcessor>().also {
            whenever(it.attachCapture()).thenReturn(true)
            whenever(it.startProcessing()).thenReturn(flow { events().forEach { emit(it) } })
        },
        utteranceFilter = mock<UtteranceFilter>().also {
            whenever(it.shouldProcessReference(any(), any(), any(), any(), anyOrNull())).thenReturn(true)
        },
        intentRecognizer = recognizer(),
        wakeWordDetector = detector,
        gracePeriodSignal = grace,
        audioFeedbackRenderer = renderer,
        translationStage = mock(),
        currentLocale = { java.util.Locale.US },
        collectionAuthority = { au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.AuthorityDecision(true, false) },
        retentionSink = mock(),
        segmentObserver = mock(),
        context = context(),
        playbackContext = EmptyPlaybackContextProvider,
        earlyConnectionOpener = opener,
        inProgressUtterance = null,
    )

    private suspend fun startAndDrain(
        engine: VoiceAsrEngine,
        scope: kotlinx.coroutines.test.TestScope,
    ) {
        engine.scope = scope
        engine.start(
            transcriber,
            AudioRoute.Speaker,
            ListeningMode.WakeWord,
            playbackBufferProvider = { PlaybackReference(FloatArray(0), sampleRateHz, null) },
            micExposureProvider = { MicExposure.Exposed },
            onIntent = { _, _, _ -> false },
        )
        scope.advanceUntilIdle()
    }

    @Test
    fun `a detection on step 3 is reported to the screen and nothing reaches recognition or the cloud`() {
        val grace = mock<GracePeriodSignal>()
        whenever(grace.isActive).thenReturn(MutableStateFlow(false))
        val renderer = mock<AudioFeedbackRenderer>()
        val dials = DialCounter()
        val heard = java.util.concurrent.atomic.AtomicInteger()
        runTest {
            val engine = buildEngine(CountingDetector(detected = true), grace, renderer, dials.opener())
            engine.wakeWordStageOnly = true
            engine.onWakeWordHeard = { heard.incrementAndGet() }
            startAndDrain(engine, this)
        }

        assertEquals("the bundle detector's hit reaches the step 3 screen once", 1, heard.get())
        assertEquals("nothing is passed to recognition on step 3", 0, transcriber.transcribeCalls)
        assertEquals("no cloud connection opens on step 3", 0, dials.dialCount())
        verify(renderer).submitEarcon(EarconId.WAKE_WORD)
        verify(grace).onWakeWordDetected()
    }

    @Test
    fun `a miss on step 3 is dropped without reaching recognition`() {
        val grace = mock<GracePeriodSignal>()
        whenever(grace.isActive).thenReturn(MutableStateFlow(false))
        val heard = java.util.concurrent.atomic.AtomicInteger()
        runTest {
            val engine = buildEngine(CountingDetector(detected = false), grace)
            engine.wakeWordStageOnly = true
            engine.onWakeWordHeard = { heard.incrementAndGet() }
            startAndDrain(engine, this)
        }

        assertEquals("a miss is not a detection", 0, heard.get())
        assertEquals("a miss never reaches recognition", 0, transcriber.transcribeCalls)
    }

    @Test
    fun `off step 3 the same utterance still reaches recognition`() {
        val grace = mock<GracePeriodSignal>()
        whenever(grace.isActive).thenReturn(MutableStateFlow(false))
        val heard = java.util.concurrent.atomic.AtomicInteger()
        runTest {
            val engine = buildEngine(CountingDetector(detected = true), grace)
            engine.wakeWordStageOnly = false
            engine.onWakeWordHeard = { heard.incrementAndGet() }
            startAndDrain(engine, this)
        }

        assertEquals("the cue still fires outside setup step 3", 1, heard.get())
        assertTrue("outside step 3 a wake hit still goes on to recognition", transcriber.transcribeCalls > 0)
    }
}
