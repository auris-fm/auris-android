package au.com.shiftyjelly.pocketcasts.voicecontrol.engine

import android.content.Context
import android.media.AudioManager
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackend
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.TranslationStage
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.VoiceAudioProcessor
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.VoiceSegmenterResult
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal
import au.com.shiftyjelly.pocketcasts.voicecontrol.mode.ListeningMode
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognizer
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRoute
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.MicExposure
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.AuthorityDecision
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.ContributionRetentionSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SegmentObserver
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.WakeWordDetector
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.WakeWordResult
import au.com.shiftyjelly.pocketcasts.repositories.cloud.EarlyConnectionOpener
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.junit.Test

/**
 * Onboarding-spec fix (E review finding 2): a signed-out question must open NO early connection
 * on trailing silence. The opener dials the route socket as soon as speech pauses; without the
 * sign-in check a signed-out utterance still opened a socket to the cloud route. The dial only
 * ever opens when the app would answer the utterance: signed in.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceAsrEngineSignedOutEarlyConnectionTest {

    @Test
    fun `trailing silence opens no early connection when signed out`() = runTest {
        val harness = Harness(signedOut = true, scope = this, scheduler = testScheduler)
        harness.engine.start(
            backend = harness.backend,
            audioRoute = AudioRoute.Speaker,
            listeningMode = ListeningMode.Continuous,
            playbackBufferProvider = { PlaybackReference(FloatArray(0), 16_000, startPositionMs = null) },
            micExposureProvider = { MicExposure.Exposed },
            onIntent = { _, _, _ -> },
        )
        harness.capture.value = VoiceSegmenterResult.TrailingSilenceBegan
        advanceUntilIdle()
        harness.engine.stop()
        assertEquals("a signed-out utterance must not dial the route socket", 0, harness.dials.get())
    }

    @Test
    fun `trailing silence opens the early connection when signed in`() = runTest {
        val harness = Harness(signedOut = false, scope = this, scheduler = testScheduler)
        harness.engine.start(
            backend = harness.backend,
            audioRoute = AudioRoute.Speaker,
            listeningMode = ListeningMode.Continuous,
            playbackBufferProvider = { PlaybackReference(FloatArray(0), 16_000, startPositionMs = null) },
            micExposureProvider = { MicExposure.Exposed },
            onIntent = { _, _, _ -> },
        )
        harness.capture.value = VoiceSegmenterResult.TrailingSilenceBegan
        advanceUntilIdle()
        harness.engine.stop()
        assertEquals("a signed-in utterance keeps its early open", 1, harness.dials.get())
    }

    private class Harness(signedOut: Boolean, scope: kotlinx.coroutines.CoroutineScope, scheduler: kotlinx.coroutines.test.TestCoroutineScheduler) {
        val dials = AtomicInteger(0)
        val capture = MutableStateFlow<VoiceSegmenterResult>(VoiceSegmenterResult.SpeechStarted(0L))
        val backend = mock<AsrBackend>()

        val engine: VoiceAsrEngine = run {
            val context = mock<Context>()
            val audioManager = mock<AudioManager>()
            val voiceAudioProcessor: VoiceAudioProcessor = mock<VoiceAudioProcessor>()
            val wakeWordDetector = mock<WakeWordDetector>()
            whenever(context.getSystemService(Context.AUDIO_SERVICE)).thenReturn(audioManager)
            whenever(audioManager.mode).thenReturn(AudioManager.MODE_NORMAL)
            whenever(voiceAudioProcessor.attachCapture()).thenReturn(true)
            whenever(voiceAudioProcessor.startProcessing()).thenReturn(capture)
            whenever(voiceAudioProcessor.peekSpeechDelta(any())).thenReturn(0 to ShortArray(0))
            kotlinx.coroutines.runBlocking {
                whenever(wakeWordDetector.detect(any(), any(), any())).thenReturn(
                    WakeWordResult(detected = false, confidence = 0f, completionSample = 4000),
                )
            }

            kotlinx.coroutines.runBlocking {
                whenever(backend.ensureReady()).thenReturn(Result.success(Unit))
            }
            // The pipeline freezes the model identity at SpeechStarted: a real spec must exist
            // or the collection loop dies before any trailing silence is seen.
            whenever(backend.requiredModel).thenReturn(
                au.com.shiftyjelly.pocketcasts.voicecontrol.asr.ModelSpec(
                    files = emptyList(),
                    targetDir = "test-model",
                ),
            )
            whenever(backend.capabilities).thenReturn(
                au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrCapabilities(supportedLanguages = emptySet()),
            )

            val opener = EarlyConnectionOpener(
                dispatcher = UnconfinedTestDispatcher(scheduler),
                open = { _, _ ->
                    dials.incrementAndGet()
                    throw UnsupportedOperationException("no socket in this test; only the DIAL is counted")
                },
                now = { 0L },
            )
            VoiceAsrEngine(
                voiceAudioProcessor = voiceAudioProcessor,
                utteranceFilter = mock(),
                intentRecognizer = mock(),
                wakeWordDetector = wakeWordDetector,
                gracePeriodSignal = mock(),
                audioFeedbackRenderer = mock(),
                templateResolver = au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.SpokenTemplateResolver(emptyMap()),
                currentLocale = { java.util.Locale.ENGLISH },
                translationStage = mock(),
                collectionAuthority = {
                    AuthorityDecision(collectionPermitted = false, fullRevocation = true)
                },
                retentionSink = ContributionRetentionSink(),
                segmentObserver = mock(),
                context = context,
                elapsedClockMs = { 0L },
                earlyConnectionOpener = opener,
                isSignedOut = { signedOut },
            ).also { it.scope = scope }
        }
    }
}
