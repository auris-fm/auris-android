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
import au.com.shiftyjelly.pocketcasts.voicecontrol.mode.ListeningMode
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.IntentRoutingInput
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognitionContext
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognizeResult
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognizer
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.EmptyPlaybackContextProvider
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRoute
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.MicExposure
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.model.ModelRef
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.CaptureContext
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.CollectionGate
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.CompletionHandoff
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.ContributionRetentionSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.ObserverHandoffScope
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SegmentObservation
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SegmentObserver
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.WakeWordDetector
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.WakeWordResult
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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
        override suspend fun transcribe(samples: FloatArray, sampleRateHz: Int) = AsrResult("play jazz", detectedLanguage = "en")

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

    /** Completed by the sink when the endpoint path publishes, whatever it decides. */
    private lateinit var completedSignal: kotlinx.coroutines.CompletableDeferred<Unit>

    /**
     * Counts the observations the engine makes through the sink's own entry point, and reports the
     * publisher's completion: the endpoint path has finished, so the assertion needs no waiting.
     */
    private inner class NoteCountingSink(private val base: ContributionRetentionSink) : ContributionRetentionSink() {
        override fun noteCaptureInputChanged(captureId: java.util.UUID): Boolean {
            notes.incrementAndGet()
            return base.noteCaptureInputChanged(captureId)
        }

        override fun completed(observation: SegmentObservation.Completed): Boolean {
            val adopted = base.completed(observation)
            completedSignal.complete(Unit)
            return adopted
        }
    }

    private fun admittedFirst(observer: SegmentObserver): CaptureContext? = admittedRef.get()

    private suspend fun runEngine(
        events: List<VoiceSegmenterResult>,
        input: ScriptedInput,
        onChangeAtChunk: Int,
        changedId: Int,
        moves: List<Pair<Int, Int>> = emptyList(),
    ): ContributionRetentionSink = kotlinx.coroutines.coroutineScope {
        admittedRef.set(null)
        notes.set(0)
        completedSignal = kotlinx.coroutines.CompletableDeferred()
        val sink = ContributionRetentionSink()
        val observer = SegmentObserver(
            gate = CollectionGate { true },
            sink = NoteCountingSink(sink),
            authority = { au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.AuthorityDecision(true, false) },
            issueAuthority = { au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.IssuedAuthority("a@b.c", "epoch-1", "disclosure-1") },
            // The production-shaped handoff: the observer completes under its own ownership, so the
            // endpoint path reaches the sink the way it does in the app.
            handoff = CompletionHandoff { context, onset, end, wake, provider, scope, live, measurement ->
                scope.completeUnderOwner(context, onset, end, wake, provider, admit = true, liveGateAllowed = live, wakeMeasurement = measurement)
            },
            onAdmittedForTest = { admittedRef.set(it) },
        )
        // Completed once the LAST scripted event has been handed to the engine. Awaiting this
        // (rather than polling a loosely written flag) is what makes "the script ran to the end"
        // a fact; the subsequent endpoint work is awaited below.
        val scriptDone = kotlinx.coroutines.CompletableDeferred<Unit>()
        val engine = VoiceAsrEngine(
            voiceAudioProcessor = processor(events) { index ->
                // A move to B and back to A both happen while the segment is still open.
                moves.firstOrNull { it.first == index }?.let { input.id = it.second }
                if (index == events.lastIndex) scriptDone.complete(Unit)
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
            playbackContext = EmptyPlaybackContextProvider,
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
        try {
            // REAL time: the engine's collector runs on Dispatchers.Default, so a virtual-time
            // timeout would expire before that work was ever given a chance to run.
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                kotlinx.coroutines.withTimeout(10_000) { scriptDone.await() }
            }
            // The endpoint path runs after the last event on the engine's own scope. Wait for the
            // publisher to report it, so the assertion reads a settled result rather than a guess.
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                kotlinx.coroutines.withTimeout(10_000) { completedSignal.await() }
            }
        } finally {
            engine.stop()
        }
        sink
    }

    private val speechFrame = PcmAudioFrame(ShortArray(320) { 16000 }, 16000)
    private val silentFrame = PcmAudioFrame(ShortArray(320) { 0 }, 16000)

    private fun segment(frames: List<PcmAudioFrame>) = VoiceSegmenterResult.SpeechEnded(frames)

    @Test
    fun `an input that changes away and back during the segment is reported by the engine`() = runTest {
        val input = ScriptedInput(id = 1)
        val sink = runEngine(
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
        checkNotNull(admittedRef.get())
        assertEquals("an A-to-B-to-A switch is ONE reported change", 1, notes.get())
    }

    @Test
    fun `an input that never leaves keeps the capture untouched`() = runTest {
        val input = ScriptedInput(id = 1)
        val sink = runEngine(
            events = listOf(
                VoiceSegmenterResult.SpeechStarted(0L),
                VoiceSegmenterResult.SpeechContinuing(utteranceGeneration = null),
                segment(listOf(speechFrame)),
            ),
            input = input,
            onChangeAtChunk = -1,
            changedId = 2,
        )
        checkNotNull(admittedRef.get())
        assertEquals("an unchanged input is never reported", 0, notes.get())
    }
}
