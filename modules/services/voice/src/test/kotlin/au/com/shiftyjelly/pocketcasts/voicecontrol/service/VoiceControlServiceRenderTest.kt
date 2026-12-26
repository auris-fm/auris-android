package au.com.shiftyjelly.pocketcasts.voicecontrol.service

import au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.AudioFeedbackRenderer
import au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.EarconId
import au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.EarconPlayer
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceResponse
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.CloudRouteActionOutcome
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.VoicePlaybackIntentExecutor
import au.com.shiftyjelly.pocketcasts.voicecontrol.tts.TtsEngine
import au.com.shiftyjelly.pocketcasts.voicecontrol.tts.TtsPlaybackIncompleteException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner

/**
 * Covers the SERVICE's side of the connection: that `renderWithFailureHandling` installs the
 * production wiring before rendering. Testing the wiring function alone establishes that the wiring
 * works, not that the service calls it — removing the call would leave that test passing.
 */
@RunWith(RobolectricTestRunner::class)
class VoiceControlServiceRenderTest {

    @Test
    fun `the service arms its failure handling before rendering`() = runTest {
        val earconPlayer = mock(EarconPlayer::class.java)
        val renderer = AudioFeedbackRenderer(earconPlayer, noopTts())
        val service = VoiceControlService().also { it.voiceSessionGate = au.com.shiftyjelly.pocketcasts.voicecontrol.service.VoiceSessionGate() }.apply {
            audioFeedbackRenderer = renderer
            voicePlaybackIntentExecutor = StubVoiceExecutor()
        }
        try {
            service.renderWithFailureHandling(noopIntent())

            // The service must have installed the production handler, so a delivery failure reaches
            // the user-visible feedback path rather than the renderer's default log.
            assertNotNull("the service must arm failure handling", renderer.onPlaybackFailure)
            renderer.onPlaybackFailure(IllegalStateException("delivery failed"))
            verify(earconPlayer).play(EarconId.ERROR)
        } finally {
            // Only the renderer is released: the service's own teardown touches dependencies this
            // focused test does not stand up, and it is not part of the connection under test.
            renderer.release()
        }
    }

    private fun noopTts() = object : TtsEngine {
        override suspend fun warmUp(language: String) = Unit
        override suspend fun speak(text: String, language: String): Boolean = true
        override fun release() = Unit
    }

    private fun noopIntent(): VoiceIntent = VoiceIntent.Playback.Pause

    private fun cloudIntent(): VoiceIntent = VoiceIntent.CloudRoute(
        request = "summarize this episode",
        tier = VoiceIntent.CloudTier.Premium,
    )

    @Test
    fun `the executor writes the REQUEST-OWNED outcome the caller minted`() = runTest {
        // : the value must belong to the REQUEST, not to a slot on the executor. The caller mints
        // the holder and passes it in, so two concurrent turns cannot race for one field -- and this case
        // reads back the holder the CALLER would read.
        val earconPlayer = mock(EarconPlayer::class.java)
        val renderer = AudioFeedbackRenderer(earconPlayer, noopTts())
        val service = VoiceControlService().also { it.voiceSessionGate = au.com.shiftyjelly.pocketcasts.voicecontrol.service.VoiceSessionGate() }.apply {
            audioFeedbackRenderer = renderer
            voicePlaybackIntentExecutor = StubVoiceExecutor { _, outcome, _ ->
                // The production write: the executor fills the caller's holder.
                outcome.action = CloudRouteActionOutcome.Unknown
                VoiceResponse.Silent
            }
        }
        val outcome = VoicePlaybackIntentExecutor.TurnOutcome()
        try {
            service.renderWithFailureHandling(cloudIntent(), outcome)

            assertEquals(
                "the outcome the executor reports must land in the CALLER'S holder",
                CloudRouteActionOutcome.Unknown,
                outcome.action,
            )
        } finally {
            renderer.release()
        }
    }

    @Test
    fun `a cancelled command gives no feedback and does not renew grace`() = runTest {
        val earconPlayer = mock(EarconPlayer::class.java)
        val renderer = AudioFeedbackRenderer(earconPlayer, noopTts())
        var executed = false
        val executor = StubVoiceExecutor { _, _, _ ->
            executed = true
            throw kotlinx.coroutines.CancellationException("caller withdrew")
        }
        val signal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal(timeoutMs = 60_000L)
        val service = VoiceControlService().also { it.voiceSessionGate = au.com.shiftyjelly.pocketcasts.voicecontrol.service.VoiceSessionGate() }.apply {
            audioFeedbackRenderer = renderer
            voicePlaybackIntentExecutor = executor
            gracePeriodSignal = signal
            voiceControlServiceController = mock(au.com.shiftyjelly.pocketcasts.voicecontrol.service.VoiceControlServiceController::class.java)
        }
        signal.onWakeWordDetected()
        val captured = signal.currentGeneration
        val timerBefore = signal.timerJobForTest()
        try {
            // The cancellation catch under test lives in renderWithFailureHandling; the dispatcher
            // Seam is not part of this boundary and the service is stood up without one.
            val result = runCatching { service.renderWithFailureHandling(VoiceIntent.Playback.Pause) }
            org.junit.Assert.assertTrue(
                "cancellation must propagate out of the service, not be swallowed: " + result,
                result.exceptionOrNull() is kotlinx.coroutines.CancellationException,
            )
            org.junit.Assert.assertTrue("the executor must have run", executed)

            // No feedback: cancellation is the caller withdrawing, not a failure to report.
            verify(earconPlayer, org.mockito.Mockito.never()).play(EarconId.ERROR)
            org.junit.Assert.assertSame("cancellation cannot reset inactivity", timerBefore, signal.timerJobForTest())
            assertEquals(captured, signal.currentGeneration)
            org.junit.Assert.assertTrue(signal.isCurrent(captured))
        } finally {
            renderer.release()
        }
    }

    /**
     * A normal service stop must not permanently disable feedback on the next start.
     *
     *requirement, and it is user-facing: `VoiceControlService` releases the renderer on every
     * stop while the renderer is a Hilt `@Singleton`, so a single one-way flag meant the SECOND session
     * had no feedback at all -- silently. Service destruction also ends a session, not the singleton.
     */
    @Test
    fun `a stop ends the session without disabling the next start`() = runTest {
        val earconPlayer = mock(EarconPlayer::class.java)
        val renderer = AudioFeedbackRenderer(earconPlayer, noopTts())
        try {
            // Session 1 ends the way stopVoiceControl() does.
            renderer.endSession()

            // Session 2 must still be able to emit: this is the property a one-way flag broke.
            var failure: Throwable? = null
            try {
                renderer.playEarcon(EarconId.ERROR)
            } catch (t: Throwable) {
                failure = t
            }
            assertEquals("a stop must leave the renderer usable, not disposed", null, failure)
            // and it must actually reach the player rather than being refused by terminal state.
            verify(earconPlayer, org.mockito.Mockito.atLeastOnce()).play(EarconId.ERROR)
        } finally {
            renderer.release()
        }
    }

    /**
     * A disposed renderer IS refused, so the fix is a split rather than a removal.
     *
     * Without this the previous case would pass if the flag were simply deleted, and "endSession does
     * not disable" would be indistinguishable from "nothing ever disables".
     */
    @Test
    fun `a disposed renderer refuses to emit`() = runTest {
        val earconPlayer = mock(EarconPlayer::class.java)
        val renderer = AudioFeedbackRenderer(earconPlayer, noopTts())
        renderer.release()

        renderer.playEarcon(EarconId.ERROR)

        verify(earconPlayer, org.mockito.Mockito.never()).play(EarconId.ERROR)
    }

    /**
     * Covers the renderer's lifecycle mapping only. The real Service.onDestroy call and reuse of the
     * same renderer/TTS by another Service are covered by VoiceControlServiceFeedbackLifecycleTest.
     */
    @Test
    fun `the stop lifecycle ends the session so the next start can still emit`() {
        val earconPlayer = mock(EarconPlayer::class.java)
        val renderer = AudioFeedbackRenderer(earconPlayer, noopTts())
        try {
            renderer.applyLifecycle(AudioFeedbackRenderer.Lifecycle.SessionEnded)

            // Session 2 must still emit: disposal here would refuse, and that is the defect.
            renderer.playEarcon(EarconId.ERROR)
            verify(earconPlayer, org.mockito.Mockito.atLeastOnce()).play(EarconId.ERROR)
        } finally {
            renderer.release()
        }
    }

    @Test
    fun `the disposal lifecycle refuses a later emit`() {
        val earconPlayer = mock(EarconPlayer::class.java)
        val renderer = AudioFeedbackRenderer(earconPlayer, noopTts())

        renderer.applyLifecycle(AudioFeedbackRenderer.Lifecycle.Disposed)

        renderer.playEarcon(EarconId.ERROR)
        verify(earconPlayer, org.mockito.Mockito.never()).play(EarconId.ERROR)
    }

    @Test
    fun `the dispatcher seam renders a spoken response in the response's own language`() = runTest {
        // The dispatcher's render lambda used to call the renderer with no language, so any line
        // rendered through it — a cloud refusal in Chinese — reached TTS as "en". The response now
        // carries its language, so this path speaks Chinese in a Chinese voice.
        val earconPlayer = mock(EarconPlayer::class.java)
        val tts = au.com.shiftyjelly.pocketcasts.voicecontrol.tts.FakeTtsEngine()
        val renderer = AudioFeedbackRenderer(earconPlayer, tts)
        val signal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal(timeoutMs = 60_000L)
        signal.onWakeWordDetected()
        val service = VoiceControlService().also { it.voiceSessionGate = au.com.shiftyjelly.pocketcasts.voicecontrol.service.VoiceSessionGate() }.apply {
            audioFeedbackRenderer = renderer
            gracePeriodSignal = signal
            intentDispatcher = VoiceIntentDispatcher()
            voiceAsrEngine = dagger.Lazy { mock(au.com.shiftyjelly.pocketcasts.voicecontrol.engine.VoiceAsrEngine::class.java) }
            voicePlaybackIntentExecutor = StubVoiceExecutor { _, _, _ -> VoiceResponse.Spoken("抱歉，我没能完成这个请求。", "zh") }
        }
        try {
            service.handleIntentForTest(VoiceIntent.Playback.Pause)

            // The dispatcher runs on the service's Main scope and the renderer renders on Main
            // too, so Robolectric's looper has to be pumped while the scan runs off-thread.
            awaitRealTime {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                tts.lastSpokenLanguage != null
            }
            assertEquals("抱歉，我没能完成这个请求。", tts.lastSpokenText)
            assertEquals("zh", tts.lastSpokenLanguage)
        } finally {
            renderer.release()
        }
    }

    /** Poll on real time: the service's scope dispatches off the test scheduler. */
    private suspend fun awaitRealTime(
        timeoutMs: Long = 5_000,
        condition: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
    }
}
