package au.com.shiftyjelly.pocketcasts.voicecontrol.engine

import android.content.Context
import android.media.AudioManager
import au.com.shiftyjelly.pocketcasts.sharedtest.MainCoroutineRule
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackend
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.ModelSpec
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.TranslationStage
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.VoiceAudioProcessor
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.VoiceSegmenterResult
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal
import au.com.shiftyjelly.pocketcasts.voicecontrol.mode.ListeningMode
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognizer
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.CloudAnswerBargeIn
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.EmptyPlaybackContextProvider
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRoute
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRouteMonitor
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.MicExposure
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.AuthorityDecision
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.ContributionRetentionSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SegmentObserver
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.WakeWordDetector
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.WakeWordResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * The engine's share of the barge-in contract: a genuine speech onset (the segmenter's
 * [VoiceSegmenterResult.SpeechStarted(0L)], which the echo filter's output feeds) must ASK the sink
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
        var claimedCount = 0
        val unclaimedReleases = mutableListOf<java.util.UUID?>()
        val claimedIds = mutableListOf<java.util.UUID?>()
        var handoverWaiting = false
        override suspend fun stopForSpeechOnset(captureId: java.util.UUID?): Boolean {
            calls += 1
            asked.complete(Unit)
            return false
        }

        override suspend fun releaseUnclaimedHandover(captureId: java.util.UUID?) {
            unclaimedReleases += captureId
        }

        override suspend fun claimHandedOverHold(captureId: java.util.UUID?): Boolean {
            claimedCount += 1
            claimedIds += captureId
            return handoverWaiting
        }

        override suspend fun releaseHandedOverHold(captureId: java.util.UUID?) {}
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
        val mixed = if (speech == null) {
            FloatArray(echo.size) { i -> echoGain * echo[i] }
        } else {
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
            header[2] = samples.size.toLong()
            return n
        }
        override fun readRange(utteranceGeneration: Long, fromSample: Int, out: ShortArray): Int {
            if (utteranceGeneration != 1L || fromSample < 0 || fromSample >= samples.size) return 0
            val n = out.size.coerceAtMost(samples.size - fromSample)
            System.arraycopy(samples, fromSample, out, 0, n)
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
        routeOutputLatencyMs: RouteOutputLatencyMs? = null,
        onsetReferenceProvider: OnsetReferenceProvider? = null,
        utteranceCaptureInstantMs: UtteranceCaptureInstantMs? = null,
        reference: () -> au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference = {
            au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(FloatArray(0), 16_000, startPositionMs = null)
        },
    ): VoiceAsrEngine {
        whenever(context.getSystemService(Context.AUDIO_SERVICE)).thenReturn(audioManager)
        whenever(audioManager.mode).thenReturn(AudioManager.MODE_NORMAL)
        whenever(voiceAudioProcessor.attachCapture()).thenReturn(true)
        whenever(voiceAudioProcessor.startProcessing()).thenReturn(capture)
        whenever(voiceAudioProcessor.peekSpeechDelta(any())).thenReturn(0 to ShortArray(0))
        // The admission reads requiredModel and the grace state on every SpeechStarted, BEFORE
        // the barge-in gate job launches: an unstubbed mock would throw there and silently
        // kill the collector before the gate ever ran.
        whenever(backend.requiredModel).thenReturn(ModelSpec(emptyList(), ""))
        whenever(gracePeriodSignal.isActive).thenReturn(kotlinx.coroutines.flow.MutableStateFlow(false))
        // The admission reads requiredModel on every SpeechStarted, BEFORE the barge-in gate
        // job launches: an unstubbed mock would throw there and silently kill the collector.
        whenever(backend.requiredModel).thenReturn(ModelSpec(emptyList(), ""))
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
            playbackContext = EmptyPlaybackContextProvider,
            cloudAnswerBargeIn = bargeIn,
            inProgressUtterance = reader,
            routeOutputLatencyMs = routeOutputLatencyMs,
            injectedOnsetReferenceProvider = onsetReferenceProvider,
            injectedUtteranceCaptureInstantMs = utteranceCaptureInstantMs,
        )
        engine.scope = this
        return engine
    }

    private fun VoiceAsrEngine.start(
        reference: () -> au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference = {
            au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(FloatArray(0), 16_000, startPositionMs = null)
        },
        audioRoute: AudioRoute = AudioRoute.Speaker,
        onsetReferenceProvider: OnsetReferenceProvider? = null,
    ) {
        start(
            backend = backend,
            audioRoute = audioRoute,
            listeningMode = ListeningMode.WakeWord,
            playbackBufferProvider = reference,
            onsetReferenceProvider = onsetReferenceProvider,
            micExposureProvider = { MicExposure.Exposed },
            onIntent = { _, _, _ -> false },
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a genuine speech onset asks the sink to stop the answer`() = runTest {
        val bargeIn = RecordingBargeIn()
        val engine = createEngine(
            bargeIn = bargeIn,
            capture = MutableStateFlow(VoiceSegmenterResult.SpeechStarted(0L)),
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
            capture = MutableStateFlow(VoiceSegmenterResult.SpeechStarted(0L)),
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
            capture = MutableStateFlow(VoiceSegmenterResult.SpeechStarted(0L)),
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
            capture = MutableStateFlow(VoiceSegmenterResult.SpeechStarted(0L)),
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
        private val flattened: ShortArray = windows.reduce { acc, w -> acc + w }

        // Capture accrues per readSnapshot call, MEMOIZED like BatchReader's: the reference
        // provider runs between the gate's header probe and its judge, so it must see exactly
        // the capture clock that probe reported.
        var currentSamples = 0
            private set
        override fun sampleRateHz(): Int = 16_000
        override fun readSnapshot(buffer: ShortArray, header: LongArray): Int {
            // The reader serves the utterance by cursor; the header reports the full retained size
            // regardless of how small the caller's probe buffer is.
            served += 1
            currentSamples = served * 1_600
            header[0] = 1L
            header[1] = 0L
            header[2] = flattened.size.toLong()
            return flattened.size.coerceAtMost(buffer.size)
        }
        override fun readRange(utteranceGeneration: Long, fromSample: Int, out: ShortArray): Int {
            if (utteranceGeneration != 1L || fromSample < 0 || fromSample >= flattened.size) return 0
            val n = out.size.coerceAtMost(flattened.size - fromSample)
            System.arraycopy(flattened, fromSample, out, 0, n)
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
            capture = MutableStateFlow(VoiceSegmenterResult.SpeechStarted(0L)),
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
            capture = MutableStateFlow(VoiceSegmenterResult.SpeechStarted(0L)),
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
            capture = MutableStateFlow(VoiceSegmenterResult.SpeechStarted(0L)),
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

    /**
     * LOW-LEVEL ECHO OUTSIDE THE ANCHORED WINDOW: a 700 ms echo sits past every delay window
     * the route can anchor, so there is no fit — but its level is far under the residual bar,
     * so the answer must keep playing (the no-fit path must neither fire at once nor break).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a low-level echo outside the latency window does not stop the answer`() = runTest {
        val bargeIn = RecordingBargeIn()
        val reference = playedReference()
        // 700 ms delay: the echoed slice sits 11,200 samples further back than the usual onset.
        val state = java.util.Random(2027L)
        val stream = FloatArray(32_000) { state.nextFloat() * 2f - 1f }
        val far = stream.copyOfRange(32_000 - 11_200 - 1_600, 32_000 - 11_200)
        val quiet = ShortArray(far.size) { i -> (0.03f * far[i] * 32767f).toInt().toShort() }
        val engine = createEngine(
            bargeIn = bargeIn,
            capture = MutableStateFlow(VoiceSegmenterResult.SpeechStarted(0L)),
            filter = realUtteranceFilter(),
            reader = WindowReader(List(12) { quiet }),
        )
        engine.start(
            reference = { au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(stream, 16_000, startPositionMs = null) },
        )
        advanceUntilIdle()
        kotlinx.coroutines.delay(200)
        assertTrue("echo outside the anchored window at low level must keep the answer playing", bargeIn.calls == 0)
        engine.stop()
    }

    /**
     * FULLY CANCELLED ECHO: the platform's echo canceller removed the answer entirely, so the
     * capture is pure speech with no reference slice to subtract. There is no fit anywhere;
     * the mic-energy judgement must still accumulate its run and stop the answer.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `near-end speech with the echo fully cancelled still stops the answer`() = runTest {
        val bargeIn = RecordingBargeIn()
        val state = java.util.Random(88L)
        val speech = FloatArray(1_600) { state.nextFloat() * 2f - 1f }
        val pure = ShortArray(1_600) { i -> (speech[i] * 32767f).toInt().toShort() }
        val engine = createEngine(
            bargeIn = bargeIn,
            capture = MutableStateFlow(VoiceSegmenterResult.SpeechStarted(0L)),
            filter = realUtteranceFilter(),
            reader = WindowReader(List(10) { pure }),
        )
        engine.start(
            reference = { au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(playedReference(), 16_000, startPositionMs = null) },
        )
        kotlinx.coroutines.withTimeout(5_000) { bargeIn.asked.await() }
        assertTrue("speech the canceller stripped of echo must still stop the answer", bargeIn.calls >= 1)
        engine.stop()
    }

    /**
     * The reader delivers SEVERAL capture windows in one snapshot and the reference is
     * TIMESTAMPED and ADVANCING: each batched window's lag is computed from its own capture
     * instant against the playhead the position implies, so a 150 ms Bluetooth echo is
     * subtracted on every window even when the poll lands several windows late. A gate that
     * anchored every search at the reference tail would miss the older windows' echoes, judge
     * them on mic energy, and wrongly stop the answer.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `an echo on a 150 ms external route is tracked through a batched snapshot`() = runTest {
        val bargeIn = RecordingBargeIn()
        val delay = 2_400 // 150 ms at 16 kHz — the route's reported output latency.
        val windowCount = 24
        val s0 = 40_000 // playback started well before the onset, so references hold a full 2 s.
        val streamState = java.util.Random(4242L)
        val stream = FloatArray(s0 + (windowCount + 1) * 1_600) { streamState.nextFloat() * 2f - 1f }
        // Window j's echo content: what was PLAYED when that window was captured, minus the delay.
        val windows = Array(windowCount) { j ->
            val from = s0 + j * 1_600 - delay
            ShortArray(1_600) { i -> (stream[from + i] * 32767f).toInt().toShort() }
        }
        val reader = BatchReader(windows.toList(), perSnapshot = 16)
        var latencyReads = 0
        var captureInstantCalls = 0
        val engine = createEngine(
            bargeIn = bargeIn,
            capture = MutableStateFlow(VoiceSegmenterResult.SpeechStarted(0L)),
            filter = realUtteranceFilter(),
            reader = reader,
            routeOutputLatencyMs = {
                latencyReads += 1
                150L
            },
            onsetReferenceProvider = OnsetReferenceProvider {
                // The RENDERED window: playback has sounded up to the capture clock's now.
                val rendered = s0 + reader.currentSamples()
                au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(
                    stream.copyOfRange(rendered - 32_000, rendered),
                    16_000,
                    startPositionMs = (rendered - 32_000) * 1000L / 16_000,
                )
            },
            utteranceCaptureInstantMs = UtteranceCaptureInstantMs { _, sample ->
                captureInstantCalls += 1
                (s0 + sample) * 1000L / 16_000
            },
        )
        engine.start(
            audioRoute = AudioRoute.BluetoothA2dpOnly,
            reference = {
                val end = s0 + reader.currentSamples()
                val samples = stream.copyOfRange(end - 32_000, end)
                au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(
                    samples,
                    16_000,
                    startPositionMs = (end - 32_000) * 1000L / 16_000,
                )
            },
        )
        advanceUntilIdle()
        kotlinx.coroutines.delay(200)
        assertTrue("the route's echo must be subtracted on every batched window", bargeIn.calls == 0)
        assertTrue(
            "rendered timestamps describe presentation: the route latency table must not be consulted",
            latencyReads == 0,
        )
        assertTrue("the gate must have used the capture instant and a second batch", captureInstantCalls >= 1 && reader.reads >= 2)
        engine.stop()
    }

    /**
     * Delivers [perSnapshot] windows per poll: a batched snapshot means the gate judges OLDER
     * windows while the capture clock has already moved past them.
     */
    private class BatchReader(
        private val windows: List<ShortArray>,
        private val perSnapshot: Int,
    ) : au.com.shiftyjelly.pocketcasts.voicecontrol.audio.InProgressUtteranceReader {
        var reads = 0
            private set

        // Capture accrues in batch quanta, MEMOIZED at each snapshot: the reference provider
        // runs between the gate's snapshot and its judge, and other readers may poll this
        // reader too — so the provider must see exactly the capture clock the gate's snapshot
        // reported, or the pair is torn and the lag lands off by the interleaved polls.
        private var memoizedSamples = 0
        fun currentSamples(): Int = memoizedSamples
        override fun sampleRateHz(): Int = 16_000
        private val flattened: ShortArray by lazy { windows.reduce { acc, w -> acc + w } }
        override fun readSnapshot(buffer: ShortArray, header: LongArray): Int {
            reads += 1
            memoizedSamples =
                (((reads + perSnapshot - 1) / perSnapshot) * perSnapshot).coerceAtMost(windows.size) * 1_600
            val total = memoizedSamples.coerceAtMost(buffer.size)
            var written = 0
            while (written < total && written + 1_600 <= buffer.size) {
                System.arraycopy(windows[written / 1_600], 0, buffer, written, 1_600)
                written += 1_600
            }
            header[0] = 1L
            header[1] = 0L
            header[2] = memoizedSamples.toLong()
            return total
        }
        override fun readRange(utteranceGeneration: Long, fromSample: Int, out: ShortArray): Int {
            if (utteranceGeneration != 1L || fromSample < 0) return 0
            val available = memoizedSamples.coerceAtMost(flattened.size)
            if (fromSample >= available) return 0
            val n = out.size.coerceAtMost(available - fromSample)
            System.arraycopy(flattened, fromSample, out, 0, n)
            return n
        }
    }

    /**
     * The RENDERED path: what has sounded falls BEHIND what was submitted (a queued, buffered
     * route), and the echo tracks the rendered timeline, not the submission. The gate must
     * judge the rendered reference through its observation position — a gate fed the submitted
     * window sees the echo 500 ms further back than it is and wrongly fires. The endpoint
     * filter keeps the submitted provider; only the gate reads the rendered one.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a rendered reference that lags the submission still places the echo`() = runTest {
        val bargeIn = RecordingBargeIn()
        val backlog = 8_000 // 500 ms of queued-but-unsounded audio.
        val acoustic = 2_400 // 150 ms
        val s0 = 40_000
        val streamState = java.util.Random(9151L)
        val stream = FloatArray(s0 + 16 * 1_600) { streamState.nextFloat() * 2f - 1f }
        // Window j's echo content: what was RENDERED when it was captured — the playhead runs
        // `backlog` behind the submission.
        val windows = Array(12) { j ->
            val from = s0 + j * 1_600 - backlog - acoustic
            ShortArray(1_600) { i -> (stream[from + i] * 32767f).toInt().toShort() }
        }
        val reader = BatchReader(windows.toList(), perSnapshot = 1)
        val engine = createEngine(
            bargeIn = bargeIn,
            capture = MutableStateFlow(VoiceSegmenterResult.SpeechStarted(0L)),
            filter = realUtteranceFilter(),
            reader = reader,
            reference = {
                // The SUBMITTED window, as the endpoint filter sees it: newest written audio.
                val end = s0 + reader.currentSamples()
                au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(
                    stream.copyOfRange(end - 32_000, end),
                    16_000,
                    startPositionMs = (end - 32_000) * 1000L / 16_000,
                )
            },
            onsetReferenceProvider = OnsetReferenceProvider {
                // The RENDERED window with the observation's position for its start.
                val rendered = s0 + reader.currentSamples() - backlog
                au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(
                    stream.copyOfRange(rendered - 32_000, rendered),
                    16_000,
                    startPositionMs = (rendered - 32_000) * 1000L / 16_000,
                )
            },
        )
        engine.start(
            reference = {
                val end = s0 + reader.currentSamples()
                au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(
                    stream.copyOfRange(end - 32_000, end),
                    16_000,
                    startPositionMs = (end - 32_000) * 1000L / 16_000,
                )
            },
            onsetReferenceProvider = OnsetReferenceProvider {
                val rendered = s0 + reader.currentSamples() - backlog
                au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(
                    stream.copyOfRange(rendered - 32_000, rendered),
                    16_000,
                    startPositionMs = (rendered - 32_000) * 1000L / 16_000,
                )
            },
        )
        advanceUntilIdle()
        kotlinx.coroutines.delay(200)
        assertTrue("echo judged against rendered audio must keep the answer playing", bargeIn.calls == 0)
        assertTrue("the gate must have judged the advancing rendered windows", reader.reads >= 3)
        engine.stop()
    }

    /**
     * The fitted lag moves mid-segment — outside the tracking neighbourhood, inside the
     * admissible window — and the reference is deterministic NON-PERIODIC noise, so only the
     * true delay correlates. The tracked search must lose the fit and the full admissible
     * range must re-find it: pure echo never stops the answer.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a lag that moves out of the tracking neighbourhood is re-found in the full window`() = runTest {
        val bargeIn = RecordingBargeIn()
        val s0 = 40_000
        val streamState = java.util.Random(777_777L)
        val stream = FloatArray(s0 + 16 * 1_600) { streamState.nextFloat() * 2f - 1f }
        val first = 2_400 // 150 ms
        val moved = 5_600 // 350 ms — 200 ms past the tracking neighbourhood
        val windows = Array(12) { j ->
            val d = if (j < 6) first else moved
            val from = s0 + j * 1_600 - d
            ShortArray(1_600) { i -> (stream[from + i] * 32767f).toInt().toShort() }
        }
        val reader = BatchReader(windows.toList(), perSnapshot = 1)
        var rendered = s0
        val engine = createEngine(
            bargeIn = bargeIn,
            capture = MutableStateFlow(VoiceSegmenterResult.SpeechStarted(0L)),
            reader = reader,
            onsetReferenceProvider = OnsetReferenceProvider {
                rendered = s0 + reader.currentSamples()
                au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(
                    stream.copyOfRange(rendered - 32_000, rendered),
                    16_000,
                    startPositionMs = (rendered - 32_000) * 1000L / 16_000,
                )
            },
            utteranceCaptureInstantMs = UtteranceCaptureInstantMs { _, sample ->
                (s0 + sample) * 1000L / 16_000
            },
        )
        engine.start(
            reference = {
                au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(stream, 16_000, startPositionMs = null)
            },
        )
        advanceUntilIdle()
        kotlinx.coroutines.delay(200)
        assertTrue("a moved lag must be re-found, not fired on", bargeIn.calls == 0)
        engine.stop()
    }

    /**
     * A SHORT timestamped reference (fewer samples than one window) must stay UNPLACEABLE —
     * no crash, no fabricated edge fit — and the gate must recover when enough PCM arrives.
     * Two unplaceable windows accumulate mic energy; the third judges against a full
     * reference again, so the run never completes and the echo-only answer keeps playing.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a short timestamped reference stays unplaceable and the gate recovers`() = runTest {
        val bargeIn = RecordingBargeIn()
        val acoustic = 2_400
        val s0 = 40_000
        val streamState = java.util.Random(202_909L)
        val stream = FloatArray(s0 + 14 * 1_600) { streamState.nextFloat() * 2f - 1f }
        val windows = Array(12) { j ->
            val from = s0 + j * 1_600 - acoustic
            ShortArray(1_600) { i -> (stream[from + i] * 32767f).toInt().toShort() }
        }
        val reader = BatchReader(windows.toList(), perSnapshot = 1)
        var providerCalls = 0
        val engine = createEngine(
            bargeIn = bargeIn,
            capture = MutableStateFlow(VoiceSegmenterResult.SpeechStarted(0L)),
            filter = realUtteranceFilter(),
            reader = reader,
            onsetReferenceProvider = OnsetReferenceProvider {
                providerCalls += 1
                // The emptiness probe is call 0; windows 0..2 see a too-short reference:
                // three LOUD pure-echo frames that must not accumulate a run.
                if (providerCalls in 1..4) {
                    val rendered = s0 - acoustic + providerCalls * 1_600
                    au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(
                        stream.copyOfRange(rendered - 800, rendered),
                        16_000,
                        startPositionMs = (rendered - 800) * 1000L / 16_000,
                    )
                } else {
                    val rendered = s0 + reader.currentSamples()
                    au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(
                        stream.copyOfRange(rendered - 32_000, rendered),
                        16_000,
                        startPositionMs = (rendered - 32_000) * 1000L / 16_000,
                    )
                }
            },
            utteranceCaptureInstantMs = UtteranceCaptureInstantMs { _, sample ->
                (s0 + sample) * 1000L / 16_000
            },
        )
        engine.start(
            reference = {
                au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(stream, 16_000, startPositionMs = null)
            },
        )
        advanceUntilIdle()
        kotlinx.coroutines.delay(200)
        assertTrue("a short reference must not crash or fire; the gate must recover", bargeIn.calls == 0)
        assertTrue("the gate must have judged past the short-reference phase", providerCalls >= 6)
        engine.stop()
    }

    /**
     * A STALE FIRST RENDER OBSERVATION: the first timestamped reference reports a position
     * 500 ms behind the truth. The gate derives each window's lag from its OWN capture instant
     * against that window's reported position, so the stale observation misplaces one window's
     * search and the next windows correct it — the run never completes. A gate that anchored
     * the whole segment on the first pairing stays biased on every window and wrongly fires.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a stale first render observation biases one window, not the segment`() = runTest {
        val bargeIn = RecordingBargeIn()
        val acoustic = 2_400 // 150 ms
        val stale = 8_000 // 500 ms — past the acoustic window's far edge
        val onset = 40_000 // the answer began well before the onset
        val streamState = java.util.Random(313_131L)
        val stream = FloatArray(onset + 14 * 1_600) { streamState.nextFloat() * 2f - 1f }
        val windows = Array(12) { j ->
            val from = onset + j * 1_600 - acoustic
            ShortArray(1_600) { i -> (stream[from + i] * 32767f).toInt().toShort() }
        }
        val reader = BatchReader(windows.toList(), perSnapshot = 1)
        var providerCalls = 0
        val engine = createEngine(
            bargeIn = bargeIn,
            capture = MutableStateFlow(VoiceSegmenterResult.SpeechStarted(0L)),
            reader = reader,
            onsetReferenceProvider = OnsetReferenceProvider {
                providerCalls += 1
                val rendered = onset + reader.currentSamples()
                val staleness = if (providerCalls == 1) stale else 0
                au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(
                    stream.copyOfRange(rendered - 32_000, rendered),
                    16_000,
                    startPositionMs = (rendered - 32_000 + staleness) * 1000L / 16_000,
                )
            },
            utteranceCaptureInstantMs = UtteranceCaptureInstantMs { _, sample ->
                (onset + sample) * 1000L / 16_000
            },
        )
        engine.start(
            reference = {
                au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(stream, 16_000, startPositionMs = null)
            },
        )
        advanceUntilIdle()
        kotlinx.coroutines.delay(200)
        assertTrue("a stale first observation must bias one window, not the segment", bargeIn.calls == 0)
        assertTrue("the gate must have judged the corrected windows", providerCalls >= 4)
        engine.stop()
    }

    /**
     * SPEECH JOINING AFTER MORE THAN FIVE SECONDS OF ECHO: the fixture runs 8.5 s (85 windows of
     * 100 ms), pure echo for the first 6.6 s, the user's speech joining at 6.6 s — well past any
     * 5 s prefix. The rendered reference ADVANCES with the capture clock. The gate must stop the
     * answer on the third mixed window (the run rule) and not before.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `speech joining after more than five seconds of echo still stops the answer`() = runTest {
        val bargeIn = RecordingBargeIn()
        val acoustic = 2_400 // 150 ms
        val s0 = 40_000 // the answer began well before the onset
        val joinAt = 66 // window index where the user's speech joins (6.6 s in)
        val total = 85
        val streamState = java.util.Random(515_151L)
        val stream = FloatArray(s0 + total * 1_600) { streamState.nextFloat() * 2f - 1f }
        val speechState = java.util.Random(9_001L)
        val windows = Array(total) { j ->
            val from = s0 + j * 1_600 - acoustic
            ShortArray(1_600) { i ->
                val v = if (j >= joinAt) (stream[from + i] + speechState.nextFloat() * 2f - 1f) / 2f else stream[from + i]
                (v * 32767f).toInt().toShort()
            }
        }
        val reader = WindowReader(windows.toList())
        var providerCalls = 0
        val engine = createEngine(
            bargeIn = bargeIn,
            capture = MutableStateFlow(VoiceSegmenterResult.SpeechStarted(0L)),
            filter = realUtteranceFilter(),
            reader = reader,
            onsetReferenceProvider = OnsetReferenceProvider {
                providerCalls += 1
                // The RENDERED window advances with the capture clock the header probe reported.
                val rendered = s0 + reader.currentSamples
                au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(
                    stream.copyOfRange(rendered - 32_000, rendered),
                    16_000,
                    startPositionMs = (rendered - 32_000) * 1000L / 16_000,
                )
            },
            utteranceCaptureInstantMs = UtteranceCaptureInstantMs { _, sample ->
                (s0 + sample) * 1000L / 16_000
            },
        )
        engine.start(
            reference = {
                au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackReference(stream, 16_000, startPositionMs = null)
            },
        )
        advanceUntilIdle()
        kotlinx.coroutines.delay(3_000)
        assertTrue("speech joining past the 5 s prefix must stop the answer", bargeIn.calls == 1)
        // EXACT: call 1 is the emptiness probe, then one provider call per judged window — so the
        // third mixed window is the `1 + joinAt + 3`-th call. A second-mixed-window stop would be
        // `1 + joinAt + 2` and must fail here.
        assertEquals("the gate must stop on the third mixed window, not before", 1 + joinAt + 3, providerCalls)
        engine.stop()
    }
}
