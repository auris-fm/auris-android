package au.com.shiftyjelly.pocketcasts.voicecontrol.engine

import android.content.Context
import android.media.AudioManager
import au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackManager
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.PlaybackContext
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceResponse
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.PlaybackContextProvider
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.PlaybackManagerPlaybackSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.VoiceActionOutcome
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.VoiceCloudRouteSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.VoicePlaybackIntentExecutor
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.VoicePlaybackSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.service.VoiceIntentDispatcher
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.ExecutionOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * EVERY EXIT CARRIES THE PRIMARY UNKNOWN: the answer hold can report its
 * auxiliary pause and then the stream throws or is cancelled. In both cases the turn's own result
 * is unobserved, so the aggregate must be the explicit unknown — never the auxiliary success.
 *
 * EVIDENCE SCOPE: this drives the real
 * [VoicePlaybackIntentExecutor] and the real [PlaybackManagerPlaybackSink] over a MOCKED
 * PlaybackManager, with a TEST cloud-route adapter standing at that boundary. It then
 * applies the dispatcher's mapping and the static aggregation directly. It does NOT cover
 * production dispatch → settlement → persisted bytes; that composition is
 * [au.com.shiftyjelly.pocketcasts.voicecontrol.upload.queue.ServiceToPersistedRecordControlTest].
 */
class CloudTurnExitControlTest {

    @Test
    fun `the hold pause followed by a thrown stream still records the primary as unobserved`() {
        val facts = runTurn(cloudRouteFor = { playback ->
            HoldThenThrow(playback, IllegalStateException("stream failed"))
        })
        assertAuxiliaryObserved(facts)
        assertTrue("a throw must still yield the primary unknown, was $facts", facts.contains(VoiceActionOutcome.NotObserved))
        assertNull("never success", aggregate(facts))
    }

    @Test
    fun `the hold pause followed by cancellation still records the primary as unobserved`() {
        val facts = runTurn(cloudRouteFor = { playback ->
            HoldThenThrow(playback, CancellationException("cancelled"))
        })
        assertAuxiliaryObserved(facts)
        assertTrue("cancellation must still yield the primary unknown, was $facts", facts.contains(VoiceActionOutcome.NotObserved))
        assertNull("never success", aggregate(facts))
    }

    @Test
    fun `an auxiliary fact plus a merely dispatched primary stays unknown`() {
        // DISPATCH IS NOT A RESULT: Dispatched proves the call was made, so it does not clear the
        // unobserved fallback (the dispatcher maps it to nothing and would drop the only marker).
        // The REAL executor reports Dispatched for pause/resume itself; the hold pause runs on the
        // real sink. So the facts reaching aggregation are exactly auxiliary-grant + dispatched-primary.
        val facts = runTurn(
            cloudRouteFor = { playback -> HoldThenPause(playback) },
        )
        assertTrue(
            "a dispatched-only primary must still be recorded unobserved, was $facts",
            facts.contains(VoiceActionOutcome.NotObserved),
        )
        assertNull("dispatched plus auxiliary may never aggregate to success", aggregate(facts))
    }

    private fun assertAuxiliaryObserved(facts: List<VoiceActionOutcome>) {
        assertTrue(
            "the hold pause must be observed, was $facts",
            facts.any { it is VoiceActionOutcome.AuxiliaryPerformed },
        )
    }

    private fun aggregate(facts: List<VoiceActionOutcome>): ExecutionOutcome? {
        val dispatcher = VoiceIntentDispatcher(au.com.shiftyjelly.pocketcasts.voicecontrol.setup.SetupPracticeHandoffRelay())
        return VoiceAsrEngine.aggregateObservations(facts.mapNotNull { dispatcher.executionOutcomeOf(it) })
    }

    @Suppress("DEPRECATION")
    private fun runTurn(
        cloudRouteFor: (PlaybackManagerPlaybackSink) -> VoiceCloudRouteSink,
    ): List<VoiceActionOutcome> {
        val context = mock<Context>()
        val audioManager = mock<AudioManager>()
        whenever(context.getSystemService(AudioManager::class.java)).thenReturn(audioManager)
        whenever(audioManager.mode).thenReturn(AudioManager.MODE_NORMAL)
        whenever(audioManager.requestAudioFocus(any(), any(), any()))
            .thenReturn(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        val real = PlaybackManagerPlaybackSink(mock<PlaybackManager>(), context)
        val route = cloudRouteFor(real)
        val executor = VoicePlaybackIntentExecutor(
            playbackSink = real,
            effectsSink = mock(),
            volumeSink = mock(),
            sleepSink = mock(),
            chapterSink = mock(),
            bookmarkSink = mock(),
            cloudRouteSink = route,
            playbackContextProvider = object : PlaybackContextProvider {
                override fun current(): PlaybackContext = PlaybackContext()
            },
            queueSink = mock(),
            playbackQuerySink = mock(),
            statsQuerySink = mock(),
            gracePeriodSignal = mock(),
            playbackManager = mock(),
            playbackContextMonitor = mock(),
        )
        (route as? HoldThenPause)?.executor = executor
        val facts = mutableListOf<VoiceActionOutcome>()
        runCatching {
            runBlocking {
                executor.execute(VoiceIntent.CloudRoute(request = "play", tier = VoiceIntent.CloudTier.Premium), onOutcome = { facts += it })
            }
        }
        return facts
    }

    /** The production hold pause, then the stream fails or is cancelled. */
    private class HoldThenThrow(
        private val playback: PlaybackManagerPlaybackSink,
        private val failure: Throwable,
    ) : au.com.shiftyjelly.pocketcasts.voicecontrol.playback.ObservingCloudRouteTestAdapter() {
        override suspend fun reportRoute(
            request: String,
            context: PlaybackContext,
        ): VoiceResponse {
            // The hold's auxiliary fact travels the executor's OWN channel, exactly as production
            // reports it; the adapter does not invent a fact of its own.
            playback.pauseAsHold(holdChannel)
            throw failure
        }
    }

    /**
     * The production hold pause, then a pause the LISTENER asked for is really executed. The executor is
     * what reports Dispatched for pause/resume (its dispatch sites), so this is the production
     * dispatched fact, not a hand-built one.
     */
    private class HoldThenPause(private val playback: PlaybackManagerPlaybackSink) : au.com.shiftyjelly.pocketcasts.voicecontrol.playback.ObservingCloudRouteTestAdapter() {
        internal var executor: VoicePlaybackIntentExecutor? = null

        override suspend fun reportRoute(
            request: String,
            context: PlaybackContext,
        ): VoiceResponse {
            playback.pauseAsHold(holdChannel)
            executor?.execute(VoiceIntent.Playback.Pause)
            return VoiceResponse.Silent
        }
    }
}
