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
import au.com.shiftyjelly.pocketcasts.voicecontrol.mode.ListeningMode
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.IntentRoutingInput
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognitionContext
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognizeResult
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognizer
import au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.CollectionGate
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRoute
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.MicExposure
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.model.ModelRef
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.ContributionRetentionSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.CaptureContext
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.ObserverHandoffScope
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SegmentObserver
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.WakeWordDetector
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.WakeWordResult
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The engine's own capture loop must spot an input change at the moment it happens.
 *
 * A start-versus-end comparison cannot see an input that switches away and back while the user is
 * still speaking, so the check runs on every collected result and the first change is sticky. These
 * controls drive the real [VoiceAsrEngine] over a scripted segmenter event list and read the fact
 * from the real observer/sink pair the production pipeline uses.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class MidSpeechInputChangeEngineControlTest {
    @get:Rule
    val mainCoroutineRule = MainCoroutineRule()

    /** The selected capture input, as the route monitor would report it. */
    private class ScriptedInput(var id: Int) : CaptureInputDeviceId {
        override fun current(): Int = id
    }

    private fun backend() = object : AsrBackend {
        override suspend fun ensureReady() = Result.success(Unit)
        override suspend fun transcribe(samples: FloatArray, sampleRateHz: Int) =
            AsrResult("play jazz", detectedLanguage = "en")

        override val requiredModel = ModelSpec(emptyList(), "")
        override val capabilities = AsrCapabilities(setOf("en"), canTranslateToEnglish = false)
        override fun release() = Unit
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

    /** Scripted input moves: index -> new id, applied BEFORE that event is emitted. */
    private var moves: List<Pair<Int, Int>> = emptyList()

    private fun processor(events: List<VoiceSegmenterResult>, between: (Int) -> Unit): VoiceAudioProcessor {
        val processor = mock<VoiceAudioProcessor>()
        whenever(processor.attachCapture()).thenReturn(true)
        whenever(processor.startProcessing()).thenReturn(
            kotlinx.coroutines.flow.flow {
                events.forEachIndexed { index, event ->
                    between(index)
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

    private val admittedRef = AtomicReference<CaptureContext?>(null)

    /** Counts the change observations the engine makes. */
    private val notes = AtomicInteger(0)

    /** Delegates every call, counting the observations made through the sink's own entry point. */
    private inner class NoteCountingSink(private val base: ContributionRetentionSink) : ContributionRetentionSink() {
        override fun noteCaptureInputChanged(captureId: java.util.UUID): Boolean {
            notes.incrementAndGet()
            return base.noteCaptureInputChanged(captureId)
        }
    }

    private fun admittedFirst(observer: SegmentObserver): CaptureContext? = admittedRef.get()

    private suspend fun runEngine(
        events: List<VoiceSegmenterResult>,
        input: ScriptedInput,
        onChangeAtChunk: Int,
        changedId: Int,
        moves: List<Pair<Int, Int>> = emptyList(),
    ): Pair<SegmentObserver, ContributionRetentionSink> {
        admittedRef.set(null)
        val sink = ContributionRetentionSink()
        val observer = SegmentObserver(
            gate = CollectionGate { true },
            sink = NoteCountingSink(sink),
            authority = { au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.AuthorityDecision(true, false) },
            onAdmittedForTest = { admittedRef.set(it) },
        )
        var emitted = 0
        val engine = VoiceAsrEngine(
            voiceAudioProcessor = processor(events) { index ->
                // A move to B and back to A both happen while the segment is still open.
                moves.firstOrNull { it.first == index }?.let { input.id = it.second }
                emitted = index + 1
            },
            utteranceFilter = mock<UtteranceFilter>().also {
                whenever(it.shouldProcessReference(any(), any(), any(), any(), anyOrNull())).thenReturn(true)
            },
            intentRecognizer = recognizer(),
            wakeWordDetector = mock<WakeWordDetector>().also {
                whenever(it.detect(any(), any(), any())).thenReturn(WakeWordResult(true, 0.9f))
            },
            gracePeriodSignal = mock<GracePeriodSignal>().also {
                whenever(it.isActive).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(false))
            },
            audioFeedbackRenderer = mock(),
            translationStage = mock(),
            currentLocale = { java.util.Locale.US },
            collectionAuthority = { au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.AuthorityDecision(true, false) },
            retentionSink = sink,
            segmentObserver = observer,
            context = context(),
            captureInputDeviceId = input,
        )
        engine.scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        engine.start(
            backend(),
            AudioRoute.Headset(hasMicrophone = true),
            ListeningMode.Continuous,
            playbackBufferProvider = { PlaybackReference(FloatArray(0), 16000, null) },
            micExposureProvider = { MicExposure.Exposed },
            onIntent = { _, _, _ -> false },
        )
        // Wait for the WHOLE script to drain, not just admission: the point of these controls is
        // which collected results the engine reports on, and a run cut short at admission would let
        // an unrun endpoint pass silently.
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline && emitted < events.size) Thread.sleep(10)
        // The endpoint path runs after the last event: give it the same budget before reading.
        Thread.sleep(1_000)
        return observer to sink
    }

    private val speechFrame = PcmAudioFrame(ShortArray(320) { 16000 }, 16000)
    private val silentFrame = PcmAudioFrame(ShortArray(320) { 0 }, 16000)

    private fun segment(frames: List<PcmAudioFrame>) = VoiceSegmenterResult.SpeechEnded(frames)

    @Test
    fun `an input that changes away and back during the segment is reported by the engine`() = runTest {
        val input = ScriptedInput(id = 1)
        val (observer, sink) = runEngine(
            events = listOf(
                VoiceSegmenterResult.SpeechStarted(0L),
                VoiceSegmenterResult.SpeechContinuing(utteranceGeneration = null),
                VoiceSegmenterResult.SpeechContinuing(utteranceGeneration = null),
                segment(listOf(speechFrame, speechFrame)),
            ),
            input = input,
            // Between the continuing event and the endpoint the selected input moves away...
            onChangeAtChunk = 1,
            changedId = 2,
            moves = listOf(1 to 2, 2 to 1),
        )
        checkNotNull(admittedFirst(observer))
        assertEquals("an A-to-B-to-A switch is ONE reported change", 1, notes.get())
    }

    @Test
    fun `an input that never leaves keeps the capture untouched`() = runTest {
        val input = ScriptedInput(id = 1)
        val (observer, sink) = runEngine(
            events = listOf(
                VoiceSegmenterResult.SpeechStarted(0L),
                VoiceSegmenterResult.SpeechContinuing(utteranceGeneration = null),
                segment(listOf(speechFrame)),
            ),
            input = input,
            onChangeAtChunk = -1,
            changedId = 2,
        )
        checkNotNull(admittedFirst(observer))
        assertEquals("an unchanged input is never reported", 0, notes.get())
    }
}