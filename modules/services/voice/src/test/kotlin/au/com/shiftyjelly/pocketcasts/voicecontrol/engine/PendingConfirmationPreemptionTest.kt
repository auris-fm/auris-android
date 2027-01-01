package au.com.shiftyjelly.pocketcasts.voicecontrol.engine

import android.content.Context
import android.media.AudioManager
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackend
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrCapabilities
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrResult
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.ModelSpec
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.TranslationStage
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.PcmAudioFrame
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.VoiceAudioProcessor
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.VoiceSegmenterResult
import au.com.shiftyjelly.pocketcasts.voicecontrol.dialog.PendingConfirmationStore
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent
import au.com.shiftyjelly.pocketcasts.voicecontrol.mode.ListeningMode
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.IntentRoutingInput
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognitionContext
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognizeResult
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognizer
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRoute
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.MicExposure
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.WakeWordDetector
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.WakeWordResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A PENDING CONFIRMATION AND THE ON-PHONE ROUTER (voice-intents.md > Multi-Turn and Confirmation):
 * while a confirmation is pending the router still classifies each utterance. A confident local
 * control that is NOT a pending answer phrase preempts the pending flow and CANCELS it; a pending
 * answer phrase (English routing text) is routed to the cloud with the pending flow intact.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PendingConfirmationPreemptionTest {

    private fun backend(text: String) = object : AsrBackend {
        override suspend fun ensureReady() = Result.success(Unit)
        override suspend fun transcribe(samples: FloatArray, sampleRateHz: Int) = AsrResult(text, detectedLanguage = "en")
        override val requiredModel = ModelSpec(emptyList(), "")
        override val capabilities = AsrCapabilities(setOf("en"), canTranslateToEnglish = false)
        override fun release() = Unit
    }

    private fun context(): Context {
        val context = mock<Context>()
        val manager = mock<AudioManager>()
        whenever(context.getSystemService(Context.AUDIO_SERVICE)).thenReturn(manager)
        whenever(manager.mode).thenReturn(AudioManager.MODE_NORMAL)
        return context
    }

    /**
     * Drives ONE utterance through the engine's real capture loop with a recognizer that returns
     * [intent] for the routing text [routerTranscript]. Returns the utterance's admitted id and
     * the intent the engine dispatched (null when nothing was dispatched).
     */
    private suspend fun kotlinx.coroutines.test.TestScope.runOneUtterance(
        store: PendingConfirmationStore,
        routerTranscript: String,
        intent: VoiceIntent?,
        mode: ListeningMode = ListeningMode.Continuous,
        wakeHit: Boolean = true,
        /** Runs inside the router call, before the intent is returned (e.g. to change the mode mid-utterance). */
        onRecognize: ((VoiceAsrEngine) -> Unit)? = null,
    ): Pair<String, CompletableDeferred<VoiceIntent?>> {
        val processor = mock<VoiceAudioProcessor>()
        whenever(processor.attachCapture()).thenReturn(true)
        whenever(processor.startProcessing()).thenReturn(
            flow {
                emit(
                    VoiceSegmenterResult.SpeechEnded(
                        listOf(PcmAudioFrame(shortArrayOf(100, 200), 16000)),
                        speechOnsetSample = 1,
                    ),
                )
            },
        )
        var engineRef: VoiceAsrEngine? = null
        val recognizer = object : VoiceRecognizer {
            override suspend fun ensureReady() = Result.success(Unit)
            override suspend fun recognize(
                input: IntentRoutingInput,
                context: VoiceRecognitionContext,
                logicalRequestId: String,
            ): VoiceRecognizeResult {
                engineRef?.let { engine -> onRecognize?.invoke(engine) }
                return VoiceRecognizeResult(intent)
            }

            override fun release() = Unit
        }
        val filter = mock<UtteranceFilter>()
        whenever(filter.shouldProcessReference(any(), any(), any(), any(), anyOrNull())).thenReturn(true)
        val wake = mock<WakeWordDetector>()
        whenever(wake.detect(any(), any(), any())).thenReturn(WakeWordResult(wakeHit, if (wakeHit) 1f else 0f))
        val signal = mock<GracePeriodSignal>().also {
            whenever(it.isActive).thenReturn(MutableStateFlow(true))
            whenever(it.currentGeneration).thenReturn(1L)
            whenever(it.isCurrent(anyOrNull())).thenReturn(true)
        }
        val translator = mock<TranslationStage>()
        whenever(translator.translate(any(), any())).thenAnswer { invocation ->
            Result.success(invocation.getArgument<String>(1))
        }
        whenever(translator.isReady(any())).thenReturn(false)

        val engine = VoiceAsrEngine(
            voiceAudioProcessor = processor,
            utteranceFilter = filter,
            intentRecognizer = recognizer,
            wakeWordDetector = wake,
            gracePeriodSignal = signal,
            audioFeedbackRenderer = mock(),
            translationStage = translator,
            currentLocale = { java.util.Locale.US },
            collectionAuthority = { au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.AuthorityDecision(true, false) },
            retentionSink = mock(),
            segmentObserver = mock(),
            context = context(),
            pendingConfirmations = store,
        )
        engine.scope = this
        engineRef = engine
        val dispatched = CompletableDeferred<VoiceIntent?>()
        var admittedId = ""
        val done = CompletableDeferred<Unit>()
        engine.start(
            backend(routerTranscript),
            AudioRoute.Speaker,
            mode,
            playbackBufferProvider = { PlaybackReference(FloatArray(0), 16000, null) },
            micExposureProvider = { MicExposure.Exposed },
            onIntent = { intentOut, _, admitted ->
                admittedId = admitted.orEmpty()
                dispatched.complete(intentOut)
                done.complete(Unit)
                false
            },
        )
        advanceUntilIdle()
        return admittedId to dispatched
    }

    private fun pending(store: PendingConfirmationStore) = store.begin(
        tool = "feedback",
        action = "send",
        arguments = mapOf("message" to "the player stops after a while"),
        question = "I'll send this feedback: the player stops after a while. Send it?",
        languageTag = "en",
    )

    @Test
    fun `a confident local control preempts a pending confirmation and cancels it`() = runTest {
        val store = PendingConfirmationStore()
        pending(store)

        val (_, dispatched) = runOneUtterance(store, "pause", VoiceIntent.Playback.Pause)

        // The local control ran (the engine dispatched it as the local intent, not a cloud route).
        assertEquals(VoiceIntent.Playback.Pause, dispatched.await())
        // …and the pending flow was cancelled.
        assertNull("a local control that is not a pending answer phrase cancels the pending flow", store.current())
    }

    @Test
    fun `a local control cancels only the pending record the utterance saw when it arrived`() = runTest {
        // A new proposal can begin while the router classifies this utterance. The preempt
        // cancels the record that was live when the utterance arrived, not the successor.
        val store = PendingConfirmationStore()
        val first = pending(store)

        val (_, dispatched) = runOneUtterance(
            store,
            "pause",
            VoiceIntent.Playback.Pause,
            onRecognize = {
                store.begin(
                    tool = "feedback",
                    action = "send",
                    arguments = mapOf("message" to "something else the listener said"),
                    question = "I'll send this feedback: something else the listener said. Send it?",
                    languageTag = "en",
                )
            },
        )

        assertEquals(VoiceIntent.Playback.Pause, dispatched.await())
        val live = store.current()
        assertNotNull("the confirmation begun during classification survives the preempt", live)
        assertNotEquals(first.pendingId, live?.pendingId)
    }

    @Test
    fun `a pending answer phrase that the router maps locally goes to the cloud with the pending flow intact`() = runTest {
        // The router can map "stop" to a local Stop-like control; while a confirmation is pending
        // the wording is a pending answer phrase, so it is NOT executed locally: it goes to the
        // cloud (as a routing-failure escalation), which decides whether it confirms, denies or
        // cancels. The pending record stays until the cloud answers.
        val store = PendingConfirmationStore()
        pending(store)

        val (_, dispatchedDeferred) = runOneUtterance(store, "stop", VoiceIntent.Playback.Pause)

        val dispatched = dispatchedDeferred.await()
        assertTrue("a pending answer phrase is routed to the cloud, got $dispatched", dispatched is VoiceIntent.CloudRoute)
        assertNotNull("the pending flow is intact while the cloud decides", store.current())
    }

    @Test
    fun `other speech while a confirmation is pending leaves the pending flow alone and is not a local preemption`() = runTest {
        // A null intent routes to the cloud as an ordinary escalation; the pending record is the
        // cloud's to resolve, not the engine's to cancel.
        val store = PendingConfirmationStore()
        pending(store)

        val (_, dispatchedDeferred) = runOneUtterance(store, "what shows are new", null)

        val dispatched = dispatchedDeferred.await()
        assertTrue("no intent -> cloud escalation, got $dispatched", dispatched is VoiceIntent.CloudRoute)
        assertNotNull("no preemption happened: the pending flow stays until the cloud settles it", store.current())
    }

    @Test
    fun `a pending answer phrase the router cannot map goes to the cloud with the pending flow intact`() = runTest {
        // "yes" usually gets no intent from the router. While a confirmation is pending it is still
        // a reply the cloud coordinator must see (voice-intents.md > Multi-turn and Confirmation) —
        // whatever the router returned, including nothing.
        val store = PendingConfirmationStore()
        pending(store)

        val (_, dispatchedDeferred) = runOneUtterance(store, "yes", null)

        val dispatched = dispatchedDeferred.await()
        assertTrue("an unmapped pending answer phrase is dispatched to the cloud, got $dispatched", dispatched is VoiceIntent.CloudRoute)
        assertNotNull("the pending flow is intact so the turn carries it", store.current())
    }

    @Test
    fun `an unaddressed local control leaves the pending confirmation untouched`() = runTest {
        // Speech the wake did not cover is not a reply to the read-back: the local control runs as
        // it would have, and the pending confirmation stays for the conversation it belongs to.
        // The utterance was captured inside grace (Continuous) but the grace closed while the
        // router was classifying it: the segment's own wake detection is the only signal it was
        // addressed, and it had none.
        val store = PendingConfirmationStore()
        pending(store)

        val (_, dispatched) = runOneUtterance(
            store,
            "pause",
            VoiceIntent.Playback.Pause,
            wakeHit = false,
            onRecognize = { engine -> engine.updateListeningMode(ListeningMode.WakeWord) },
        )

        assertEquals(VoiceIntent.Playback.Pause, dispatched.await())
        assertNotNull("unaddressed speech does not cancel the pending confirmation", store.current())
    }

    @Test
    fun `an unaddressed yes while a confirmation is pending is not dispatched to the cloud`() = runTest {
        // Outside the follow-up window, a segment the wake did not cover is room speech, not a
        // reply: a pending confirmation does not turn it into a cloud turn.
        val store = PendingConfirmationStore()
        pending(store)

        val (_, dispatchedDeferred) = runOneUtterance(store, "yes", null, mode = ListeningMode.WakeWord, wakeHit = false)

        assertFalse("an unaddressed segment is not dispatched", dispatchedDeferred.isCompleted)
        assertNotNull("the pending flow is left for the conversation it belongs to", store.current())
    }
}
