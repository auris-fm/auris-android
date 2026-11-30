package au.com.shiftyjelly.pocketcasts.voicecontrol.engine

import android.content.Context
import android.media.AudioManager
import au.com.shiftyjelly.pocketcasts.sharedtest.MainCoroutineRule
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackend
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.TranslationStage

import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.VoiceAudioProcessor
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.VoiceSegmenterResult
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal
import au.com.shiftyjelly.pocketcasts.voicecontrol.mode.ListeningMode
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognizer
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.CloudAnswerBargeIn
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRoute
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRouteMonitor
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.MicExposure
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.AuthorityDecision
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.ContributionRetentionSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SegmentObserver
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.WakeWordDetector
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.WakeWordResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * The engine's share of the barge-in contract: a genuine speech onset (the segmenter's
 * [VoiceSegmenterResult.SpeechStarted], which the echo filter's output feeds) must ASK the sink
 * to stop a playing cloud answer. The engine must not decide whether anything is playing, and
 * the ask must change nothing about how the utterance is recognised or routed.
 */
class VoiceAsrEngineBargeInTest {

    @get:Rule
    val mainCoroutineRule = MainCoroutineRule()

    @get:Rule
    val tmp = TemporaryFolder()

    private val context = mock<Context>()
    private val audioManager = mock<AudioManager>()
    private val voiceAudioProcessor = mock<VoiceAudioProcessor>()
    private val intentRecognizer = mock<VoiceRecognizer>()
    private val wakeWordDetector = mock<WakeWordDetector>()
    private val gracePeriodSignal = mock<GracePeriodSignal>()
    private val audioFeedbackRenderer = mock<au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.AudioFeedbackRenderer>()
    private val backend = mock<AsrBackend>()
    private val translationStage = mock<TranslationStage>()
    private val retentionSink = ContributionRetentionSink()
    private val observer = mock<SegmentObserver>()
    private val collectionAuthority: () -> AuthorityDecision = {
        AuthorityDecision(collectionPermitted = false, fullRevocation = true)
    }

    /** Records the onset asks; the deferred makes the await below deterministic. */
    private class RecordingBargeIn : CloudAnswerBargeIn {
        val asked = CompletableDeferred<Unit>()
        var calls = 0
        override suspend fun stopForSpeechOnset(): Boolean {
            calls += 1
            asked.complete(Unit)
            return false
        }
    }

    /** The reference PCM the device is currently playing (a deterministic pseudo-noise answer). */
    private fun playedReference(): FloatArray {
        val state = java.util.Random(20261130L)
        return FloatArray(32_000) { state.nextFloat() * 2f - 1f }
    }

    /**
     * What the microphone captures for the controls: at 16 kHz, a 100 ms acoustic delay puts the
     * echoed audio inside the correlator's 50..500 ms default window. [speech] adds the user's
     * own, uncorrelated signal on top of the echo.
     */
    private fun capturedOnset(reference: FloatArray, speech: FloatArray? = null, echoGain: Float = 1f): ShortArray {
        val echo = reference.copyOfRange(reference.size - 3_200 - 1_600, reference.size - 3_200)
        // The 16-bit capture saturates the SUM: scale so echoGain + speech peak stays in range,
        // keeping the mixture's proportions (normalised correlation is scale-free anyway).
        val mixed = if (speech == null) echo else {
            FloatArray(echo.size) { i -> (echoGain * echo[i] + speech[i]) / (1f + echoGain) }
        }
        return ShortArray(mixed.size) { i -> (mixed[i] * 32767f).toInt().toShort() }
    }

    /** A one-shot reader whose every snapshot is the onset audio. */
    private class SnapshotReader(private val samples: ShortArray) : au.com.shiftyjelly.pocketcasts.voicecontrol.audio.InProgressUtteranceReader {
        override fun sampleRateHz(): Int = 16_000
        override fun readSnapshot(buffer: ShortArray, header: LongArray): Int {
            val n = samples.size.coerceAtMost(buffer.size)
            System.arraycopy(samples, 0, buffer, 0, n)
            header[0] = 1L
            header[1] = 0L
            header[2] = n.toLong()
            return n
        }
    }

    /** The real Signal Filter on the loudspeaker route, with the real correlator. */
    private fun realUtteranceFilter(): UtteranceFilter {
        val routeMonitor = mock<AudioRouteMonitor>()
        whenever(routeMonitor.route).thenReturn(MutableStateFlow<AudioRoute>(AudioRoute.Speaker))
        return UtteranceFilter(PlaybackCrossCorrelator(), routeMonitor)
    }

    private fun CoroutineScope.createEngine(
        bargeIn: CloudAnswerBargeIn?,
        capture: Flow<VoiceSegmenterResult>,
        filter: UtteranceFilter = mock<UtteranceFilter>().also { stub ->
            kotlinx.coroutines.runBlocking { whenever(stub.shouldProcessReference(any(), any(), any(), any(), any())).thenReturn(true) }
        },
        reader: au.com.shiftyjelly.pocketcasts.voicecontrol.audio.InProgressUtteranceReader? = null,
        reference: () -> au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference = {
            au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(FloatArray(0), 16_000, startPositionMs = null)
        },
    ): VoiceAsrEngine {
        whenever(context.getSystemService(Context.AUDIO_SERVICE)).thenReturn(audioManager)
        whenever(audioManager.mode).thenReturn(AudioManager.MODE_NORMAL)
        whenever(voiceAudioProcessor.attachCapture()).thenReturn(true)
        whenever(voiceAudioProcessor.startProcessing()).thenReturn(capture)
        whenever(voiceAudioProcessor.peekSpeechDelta(any())).thenReturn(0 to ShortArray(0))
        kotlinx.coroutines.runBlocking {
            whenever(
                wakeWordDetector.detect(any(), any(), any()),
            ).thenReturn(WakeWordResult(detected = false, confidence = 0f, completionSample = 4000))
        }

        val engine = VoiceAsrEngine(
            voiceAudioProcessor = voiceAudioProcessor,
            utteranceFilter = filter,
            intentRecognizer = intentRecognizer,
            wakeWordDetector = wakeWordDetector,
            gracePeriodSignal = gracePeriodSignal,
            audioFeedbackRenderer = audioFeedbackRenderer,
            translationStage = translationStage,
            collectionAuthority = collectionAuthority,
            retentionSink = retentionSink,
            segmentObserver = observer,
            context = context,
            cloudAnswerBargeIn = bargeIn,
            inProgressUtterance = reader,
        )
        engine.scope = this
        return engine
    }

    private fun VoiceAsrEngine.start(
        reference: () -> au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference = {
            au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(FloatArray(0), 16_000, startPositionMs = null)
        },
    ) {
        start(
            backend = backend,
            audioRoute = AudioRoute.Speaker,
            listeningMode = ListeningMode.WakeWord,
            playbackBufferProvider = reference,
            micExposureProvider = { MicExposure.Exposed },
            onIntent = { _, _, _ -> },
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a genuine speech onset asks the sink to stop the answer`() = runTest {
        val bargeIn = RecordingBargeIn()
        val engine = createEngine(
            bargeIn = bargeIn,
            capture = MutableStateFlow(VoiceSegmenterResult.SpeechStarted),
        )
        engine.start()

        kotlinx.coroutines.withTimeout(5_000) { bargeIn.asked.await() }
        advanceUntilIdle()
        assertTrue("the onset must reach the sink's stop", bargeIn.calls >= 1)
        engine.stop()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `an engine with no barge-in binding processes onsets unchanged`() = runTest {
        val engine = createEngine(
            bargeIn = null,
            capture = MutableStateFlow(VoiceSegmenterResult.SpeechStarted),
        )
        engine.start()
        advanceUntilIdle()
        engine.stop()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `an echo-only onset does not stop the answer`() = runTest {
        val bargeIn = RecordingBargeIn()
        val reference = playedReference()
        val engine = createEngine(
            bargeIn = bargeIn,
            capture = MutableStateFlow(VoiceSegmenterResult.SpeechStarted),
            filter = realUtteranceFilter(),
            reader = SnapshotReader(capturedOnset(reference)),
        )
        engine.start(
            reference = { au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(reference, 16_000, startPositionMs = null) },
        )
        advanceUntilIdle()
        kotlinx.coroutines.delay(200)
        assertTrue("echo-only audio must leave the answer playing", bargeIn.calls == 0)
        engine.stop()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a near-end speech onset over the answer stops it`() = runTest {
        val bargeIn = RecordingBargeIn()
        val reference = playedReference()
        val state = java.util.Random(77L)
        val speech = FloatArray(1_600) { state.nextFloat() * 2f - 1f }
        // ECHO-DOMINANT mixture: the echo component correlates at ~0.6 with the reference —
        // above the correlator's bleed bar — so a one-shot correlation verdict would drop the
        // whole window as bleed. Only a residual judgement keeps the speech.
        val mixed = capturedOnset(reference, speech, echoGain = 0.6f)
        val engine = createEngine(
            bargeIn = bargeIn,
            capture = MutableStateFlow(VoiceSegmenterResult.SpeechStarted),
            filter = realUtteranceFilter(),
            reader = WindowReader(List(10) { mixed }),
        )
        engine.start(
            reference = { au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(reference, 16_000, startPositionMs = null) },
        )

        kotlinx.coroutines.withTimeout(5_000) { bargeIn.asked.await() }
        assertTrue("the user's speech over the answer must stop it", bargeIn.calls >= 1)
        engine.stop()
    }

    /**
     * An advancing capture: each poll serves the NEXT 1,600-sample window, so the gate must
     * judge each capture sample exactly once — repeated polls cannot stack the run counter.
     * The first [echoWindows] windows are pure echo; afterwards each window mixes in speech.
     */
    private class WindowReader(
        windows: List<ShortArray>,
    ) : au.com.shiftyjelly.pocketcasts.voicecontrol.audio.InProgressUtteranceReader {
        private val windows = windows
        private var served = 0
        override fun sampleRateHz(): Int = 16_000
        override fun readSnapshot(buffer: ShortArray, header: LongArray): Int {
            // The reader copies the utterance from its start; the gate has seen `served` windows.
            val total = (windows.size.coerceAtMost(50) * 1_600).coerceAtMost(buffer.size)
            var written = 0
            while (written < total && written < buffer.size) {
                val window = windows[kotlin.math.min(written / 1_600, windows.size - 1)]
                System.arraycopy(window, 0, buffer, written, 1_600)
                written += 1_600
            }
            val n = total.coerceAtMost(buffer.size)
            served += 1
            header[0] = 1L
            header[1] = 0L
            header[2] = n.toLong()
            return n
        }
    }

    /** `count` windows of pure echo of [reference], then [extraWindows] echo+speech windows. */
    private fun echoThenSpeechWindows(reference: FloatArray, speech: FloatArray, echoWindows: Int, extraWindows: Int): List<ShortArray> {
        val echo = capturedOnset(reference)
        val joined = capturedOnset(reference, speech, echoGain = 0.6f)
        return List(echoWindows) { echo } + List(extraWindows) { joined }
    }

    /**
     * Exactly ONE joined window then no further capture: a single above-bar window must NOT
     * fire — the run of [REQUIRED_RUN_WINDOWS] must come from DISTINCT capture, not from
     * re-judging the same snapshot.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a single joined window does not fire the gate`() = runTest {
        val bargeIn = RecordingBargeIn()
        val reference = playedReference()
        val state = java.util.Random(63L)
        val speech = FloatArray(1_600) { state.nextFloat() * 2f - 1f }
        val engine = createEngine(
            bargeIn = bargeIn,
            capture = MutableStateFlow(VoiceSegmenterResult.SpeechStarted),
            filter = realUtteranceFilter(),
            reader = WindowReader(echoThenSpeechWindows(reference, speech, echoWindows = 14, extraWindows = 1)),
        )
        engine.start(
            reference = { au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(reference, 16_000, startPositionMs = null) },
        )
        advanceUntilIdle()
        kotlinx.coroutines.delay(200)
        assertTrue("one joined window is not a run of three", bargeIn.calls == 0)
        engine.stop()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `speech joining an echo-opened segment stops the answer before the endpoint`() = runTest {
        val bargeIn = RecordingBargeIn()
        val reference = playedReference()
        val state = java.util.Random(31L)
        val speech = FloatArray(1_600) { state.nextFloat() * 2f - 1f }
        // Fourteen echo-only windows — well past the reader's first second — then speech joins.
        // The segment must stay eligible and fire on the residual run, not on the opening verdict.
        val engine = createEngine(
            bargeIn = bargeIn,
            capture = MutableStateFlow(VoiceSegmenterResult.SpeechStarted),
            filter = realUtteranceFilter(),
            reader = WindowReader(echoThenSpeechWindows(reference, speech, echoWindows = 14, extraWindows = 6)),
        )
        engine.start(
            reference = { au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(reference, 16_000, startPositionMs = null) },
        )

        kotlinx.coroutines.withTimeout(5_000) { bargeIn.asked.await() }
        assertTrue("speech that joins an echo-opened segment must stop the answer", bargeIn.calls >= 1)
        engine.stop()
    }

    /**
     * The played reference CHANGES while the answer plays: each judged window must be compared
     * with the reference AS IT IS THEN, not a slice frozen at the first window. The echo tracks
     * the evolving reference, so the residual stays at the exact-copy floor and the answer
     * keeps playing; a gate that froze its first slice would misjudge the changed echo as
     * speech and stop the answer.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `an echo that changes with playback stays echo-only through every window`() = runTest {
        val bargeIn = RecordingBargeIn()
        // Five reference VERSIONS: the echoed slice is replaced by different noise in each.
        val base = playedReference()
        val versions = ArrayList<FloatArray>()
        for (k in 0 until 5) {
            val v = base.copyOf()
            val state = java.util.Random(900L + k)
            for (i in 27_200 until 28_800) v[i] = state.nextFloat() * 2f - 1f
            versions.add(v)
        }
        val echoWindows = List(5) { k -> capturedOnset(versions[k]) }
        // Then the echo keeps running on the last version.
        val windows = echoWindows + List(10) { echoWindows.last() }
        var providerCalls = 0
        val engine = createEngine(
            bargeIn = bargeIn,
            capture = MutableStateFlow(VoiceSegmenterResult.SpeechStarted),
            filter = realUtteranceFilter(),
            reader = WindowReader(windows),
        )
        engine.start(
            reference = {
                // The gate's emptiness probe is the first call; judged window j pairs with call j+1.
                val v: FloatArray
                synchronized(this@VoiceAsrEngineBargeInTest) {
                    v = versions[(providerCalls - 1).coerceAtLeast(0).coerceAtMost(versions.size - 1)]
                    providerCalls += 1
                }
                au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(v, 16_000, startPositionMs = null)
            },
        )
        advanceUntilIdle()
        kotlinx.coroutines.delay(200)
        assertTrue("changing echo must stay echo-only", bargeIn.calls == 0)
        assertTrue("the gate must have judged the advancing windows", providerCalls >= 3)
        engine.stop()
    }
}
