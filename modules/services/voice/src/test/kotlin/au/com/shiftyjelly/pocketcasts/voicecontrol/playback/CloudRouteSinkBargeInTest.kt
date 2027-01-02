package au.com.shiftyjelly.pocketcasts.voicecontrol.playback

// BARGE-IN TESTS (interruption contract, cloud-assistant.md > Interruption). Kept in a dedicated
// file: the contract has its own two paths (live-socket interrupt frame, closed-socket pending
// report) and its own failure modes. The fixtures mirror CloudRouteSinkTest's TestDeps shape
// (same fake transports, same event flows) so the two suites stay readable as one body of work.

import au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteErrorCodes
import au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteEvent
import au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTokenProviding
import au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnFrame
import au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransport
import au.com.shiftyjelly.pocketcasts.repositories.fingerprint.FingerprintTimingManager
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.Completion
import au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.EarconId
import au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.SpokenTemplateResolver
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.PlaybackContext
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceResponse
import java.util.Collections
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.timeout
import org.mockito.kotlin.times
import org.mockito.kotlin.whenever

private val playbackContext = PlaybackContext(
    episodeId = "episode-id",
    podcastId = "podcast-id",
    referencePositionMs = 1_230_000L,
    clientPositionMs = 50_000L,
)
private const val FIRST_WIRE_ID = "6f9619ff-8b86-d011-b42d-00c04fc964ff"

private val RETAINED_CAPTURE_ID: java.util.UUID = java.util.UUID.fromString(FIRST_WIRE_ID)
private const val SECOND_WIRE_ID = "6f9619ff-8b86-d011-b42d-00c04fc964fe"
private const val THIRD_WIRE_ID = "6f9619ff-8b86-d011-b42d-00c04fc964fd"
private const val FOURTH_WIRE_ID = "6f9619ff-8b86-d011-b42d-00c04fc964fc"

/**
 * The engine never emits onset 0 (0 is the UNKNOWN sentinel, mapped to a null onset), so a turn
 * CARRYING 0 is by construction not fresh speech: the gate's explicit stand-in for the
 * interrupting speech's late tail in contract tests whose harness does not drive the clock.
 */
private const val STALE_ONSET_MS = 0L

/** A transport fake that records the auth frames it is handed, its interrupt sends, and the order of both. */
private class RecordingTransport(
    private val events: Flow<CloudRouteEvent>,
    private val authFrames: MutableList<CloudTurnFrame.Authenticate>,
    private val interrupts: MutableList<Pair<String, Long?>>,
    private val order: MutableList<String> = Collections.synchronizedList(mutableListOf()),
    private val interruptAccepted: Boolean = false,
) : CloudTurnTransport {
    override fun exchange(frame: CloudTurnFrame): Flow<CloudRouteEvent> = kotlinx.coroutines.flow.flow {
        val auth = frame as CloudTurnFrame.Authenticate
        order.add("auth:${auth.requestId}")
        authFrames.add(auth)
        events.collect { emit(it) }
    }

    override fun terminate() {
        order.add("terminate")
    }

    override fun sendInterrupt(requestId: String, playbackPositionMs: Long?): Boolean {
        order.add("interrupt:$requestId")
        interrupts.add(requestId to playbackPositionMs)
        return interruptAccepted
    }
}

internal class CloudRouteSinkBargeInTest {

    /*
     * PATH 1: the turn socket is live — the onset stops the answer AND the frame goes out, and
     * frames still in flight afterwards cannot restart (or re-duck around) the silenced answer.
     */

    /**
     * ONE FAILURE PER INTERRUPT, TERMINAL-FIRST ORDER (final rule in core PR 308): a false
     * speech onset holds the settlement, the `internal_error` terminal lands with no successor
     * waiting, so the interrupted turn renders its own failure. The LATE utterance of the same
     * speech (captured before the terminal, completing after it) is discarded silently, and
     * speech that starts AFTER the terminal is a fresh question and SUBMITS — whose auth frame
     * carries no interruption report, because any error terminal drops the pending correction.
     */
    @Test
    fun `internal_error renders - the same speech's late utterance discards silently - fresh speech submits`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(1200L)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val stream = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        stream.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        stream.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
        val deps = CloudRouteSinkBargeInDeps(
            audioPlayer = player,
            events = stream.completingAtTerminal(),
            interruptAccepted = true,
        )
        val sink = deps.sink(authFrames, interrupts)

        val feedbackA = CompletableDeferred<VoiceResponse>()
        val turnA = launch(Dispatchers.Default) {
            feedbackA.complete(sink.routeToCloud("first", playbackContext, admitted = FIRST_WIRE_ID, speechStartedAtMs = deps.engineSpeechStarted()).feedback)
        }
        org.mockito.kotlin.verify(player, timeout(2_000)).play()
        val onsetEpoch = deps.engineSpeechStarted()
        assertTrue("a playing answer makes the onset barge-in", sink.stopForSpeechOnset(RETAINED_CAPTURE_ID))

        // Terminal-first, pinned: the error is emitted before any follow-up route begins.
        stream.tryEmit(CloudRouteEvent.Error(code = CloudRouteErrorCodes.INTERNAL_ERROR, message = ""))
        assertEquals(VoiceResponse.Earcon(EarconId.ERROR), withTimeout(10_000) { feedbackA.await() })

        // The late utterance of the SAME speech (no new onset since the barge-in) is the
        // failed turn's own tail: discarded, silent, never dispatched.
        val late = sink.routeToCloud("late tail", playbackContext, admitted = SECOND_WIRE_ID, speechStartedAtMs = onsetEpoch)
        assertEquals(VoiceResponse.Silent, late.feedback)
        assertEquals("the late tail must never reach the wire", 1, authFrames.size)

        // Speech epoch 2 after the terminal: a fresh question, whose onset the engine's
        // barge-in gate may have REJECTED — the epoch is carried regardless. It submits, and
        // its auth frame carries NO interruption report: any error terminal dropped it.
        // NOTE: no sink stopForSpeechOnset here on purpose.
        val fresh = sink.routeToCloud("fresh question", playbackContext, admitted = THIRD_WIRE_ID, speechStartedAtMs = deps.engineSpeechStarted())
        assertEquals("fresh speech after the failure must be dispatched", 2, authFrames.size)
        assertEquals("any error terminal drops the pending correction", null, authFrames[1].interrupts)
        withTimeout(10_000) { turnA.join() }
    }

    /**
     * ONE FAILURE PER INTERRUPT, GATE-FIRST ORDER: the follow-up registers at the settlement
     * gate BEFORE the terminal lands, so the terminal hands the report to it — the
     * `internal_error` turn's own line stays silent and the gate's error earcon is the one
     * failure. Admission is spied to pin the ordering without sleeps: the error is emitted
     * only after the follow-up has passed admission (it suspends in the gate right after).
     */
    @Test
    fun `internal_error with a successor waiting at the gate - the gate's earcon is the one failure`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(1200L)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val stream = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        stream.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        stream.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
        val deps = CloudRouteSinkBargeInDeps(
            audioPlayer = player,
            events = stream.completingAtTerminal(),
            interruptAccepted = true,
        )
        val sink = deps.sink(authFrames, interrupts)

        val feedbackA = CompletableDeferred<VoiceResponse>()
        val feedbackB = CompletableDeferred<VoiceResponse>()
        val turnA = launch(Dispatchers.Default) {
            feedbackA.complete(sink.routeToCloud("first", playbackContext, admitted = FIRST_WIRE_ID, speechStartedAtMs = deps.engineSpeechStarted()).feedback)
        }
        org.mockito.kotlin.verify(player, timeout(2_000)).play()
        val onsetEpoch = deps.engineSpeechStarted()
        assertTrue(sink.stopForSpeechOnset(RETAINED_CAPTURE_ID))

        val turnB = launch {
            feedbackB.complete(sink.routeToCloud("second", playbackContext, admitted = SECOND_WIRE_ID, speechStartedAtMs = onsetEpoch).feedback)
        }
        // PINNED gate-first, no sleeps: the successor is launched on THIS test's dispatcher,
        // so it runs only while this body suspends. One yield starts it; its route has no
        // suspension between entry and the gate's own await, so when the yield returns the
        // successorWaiting flag is already set and stable - then, and only then, the terminal.
        // THIS RESTS ON THE GATE'S two turnMutex.withLock CALLS BEING UNCONTENDED (no
        // suspension between them): if a future change makes the gate block on the lock here,
        // the yield no longer guarantees registration and this becomes a silent order flip.
        withTimeout(10_000) { yield() }
        stream.tryEmit(CloudRouteEvent.Error(code = CloudRouteErrorCodes.INTERNAL_ERROR, message = ""))

        withTimeout(10_000) {
            turnA.join()
            turnB.join()
        }
        assertEquals("the terminal's own line stays silent", VoiceResponse.Silent, feedbackA.await())
        assertEquals("the gate's earcon is the one failure", VoiceResponse.Earcon(EarconId.ERROR), feedbackB.await())
        assertEquals("the follow-up was never dispatched", 1, authFrames.size)
    }

    /**
     * Only `internal_error` hands the report to the gate. Any OTHER error terminal — here
     * `budget_exceeded` — renders its OWN failure even with a successor waiting, and that
     * successor's discard stays silent.
     */
    @Test
    fun `budget_exceeded renders its own failure and the gate discard stays silent`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(1200L)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val stream = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        stream.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        stream.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
        val deps = CloudRouteSinkBargeInDeps(
            audioPlayer = player,
            events = stream.completingAtTerminal(),
            interruptAccepted = true,
        )
        val sink = deps.sink(authFrames, interrupts)

        val feedbackA = CompletableDeferred<VoiceResponse>()
        val feedbackB = CompletableDeferred<VoiceResponse>()
        val turnA = launch(Dispatchers.Default) {
            feedbackA.complete(sink.routeToCloud("first", playbackContext, admitted = FIRST_WIRE_ID, speechStartedAtMs = deps.engineSpeechStarted()).feedback)
        }
        org.mockito.kotlin.verify(player, timeout(2_000)).play()
        val onsetEpoch = deps.engineSpeechStarted()
        assertTrue(sink.stopForSpeechOnset(RETAINED_CAPTURE_ID))

        val turnB = launch {
            feedbackB.complete(sink.routeToCloud("second", playbackContext, admitted = SECOND_WIRE_ID, speechStartedAtMs = onsetEpoch).feedback)
        }
        // PINNED gate-first, no sleeps: same dispatcher parking as the internal_error control.
        // THIS RESTS ON THE GATE'S two turnMutex.withLock CALLS BEING UNCONTENDED (no
        // suspension between them): if a future change makes the gate block on the lock here,
        // the yield no longer guarantees registration and this becomes a silent order flip.
        withTimeout(10_000) { yield() }
        stream.tryEmit(CloudRouteEvent.Error(code = "budget_exceeded", message = ""))

        withTimeout(10_000) {
            turnA.join()
            turnB.join()
        }
        assertEquals("the terminal's own error is the report", VoiceResponse.Earcon(EarconId.ERROR), feedbackA.await())
        assertEquals("the discard is silent — the failure was reported once", VoiceResponse.Silent, feedbackB.await())
        assertEquals(1, authFrames.size)
    }

    /**
     * REFUSAL THEN TERMINAL: the refused interrupt's discard earcon is the report; the turn's
     * own terminal (its `done` still arrives) renders as before, and a LATER `error` terminal
     * for the same request never reports again.
     */
    @Test
    fun `refusal then terminal - the discard is the one failure and the late terminal stays silent`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(600L)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val stream = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        stream.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        stream.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
        val deps = CloudRouteSinkBargeInDeps(
            audioPlayer = player,
            events = stream.completingAtTerminal(),
            interruptAccepted = false,
        )
        val sink = deps.sink(authFrames, interrupts)

        val feedbackA = CompletableDeferred<VoiceResponse>()
        val turnA = launch(Dispatchers.Default) {
            feedbackA.complete(sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID).feedback)
        }
        org.mockito.kotlin.verify(player, timeout(2_000)).play()
        assertTrue(sink.stopForSpeechOnset(RETAINED_CAPTURE_ID))

        // The refused interrupt's discard reports with the earcon.
        val followUp = sink.routeToCloud("follow-up", playbackContext, admitted = SECOND_WIRE_ID, isLiveGraceTurn = true, speechStartedAtMs = STALE_ONSET_MS)
        assertEquals(VoiceResponse.Earcon(EarconId.ERROR), followUp.feedback)
        assertEquals(1, authFrames.size)

        // A late error terminal for the SAME request: the failure was already reported by the
        // discard — the arm stays silent, and no second failure sounds.
        stream.tryEmit(CloudRouteEvent.Error(code = "budget_exceeded", message = ""))
        assertEquals(VoiceResponse.Silent, withTimeout(10_000) { feedbackA.await() })
        assertEquals("no follow-up frame ever reached the wire", 1, authFrames.size)
    }

    /**
     * The same hold-back as `refusal then terminal`, with the TERMS code: the interrupted
     * turn's `terms_outdated` terminal lands after its failure was already reported by the
     * refused interrupt's discard — the error arm takes the SILENT branch, and the
     * updated-terms notice/notification signal never fires (docs/specs/accounts.md, After
     * "Not now": the signal only rides a refusal THIS arm actually rendered).
     */
    @Test
    fun `a terms_outdated terminal on an already-reported turn stays silent and raises no notice`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(600L)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val stream = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        stream.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        stream.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
        var termsHoldRequests = 0
        val deps = CloudRouteSinkBargeInDeps(
            audioPlayer = player,
            events = stream.completingAtTerminal(),
            interruptAccepted = false,
            onTermsHold = { termsHoldRequests += 1 },
        )
        val sink = deps.sink(authFrames, interrupts)

        val feedbackA = CompletableDeferred<VoiceResponse>()
        val turnA = launch(Dispatchers.Default) {
            feedbackA.complete(sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID).feedback)
        }
        org.mockito.kotlin.verify(player, timeout(2_000)).play()
        assertTrue(sink.stopForSpeechOnset(RETAINED_CAPTURE_ID))

        // The late terms_outdated terminal: already reported by the interrupt discard —
        // silent, and no notice signal.
        stream.tryEmit(CloudRouteEvent.Error(code = CloudRouteErrorCodes.TERMS_OUTDATED, message = ""))
        assertEquals(VoiceResponse.Silent, withTimeout(10_000) { feedbackA.await() })
        assertEquals("an already-reported refusal must not re-offer the notice", 0, termsHoldRequests)
    }

    /**
     * REFUSAL, THEN TERMINAL, THEN THE FOLLOW-UP: the refusal records its claim on the HELD
     * settlement, so the terminal that lands before any successor consumed the obligation
     * KEEPS that claim and stays silent — then the follow-up's earcon is the one failure.
     * (RED before the held-claim fix: the terminal overwrote the claim, rendered its own
     * failure, and the discard went silent — two reports.)
     */
    @Test
    fun `refusal - terminal before any successor - the follow-up still reports the discard`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(600L)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val stream = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        stream.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        stream.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
        val deps = CloudRouteSinkBargeInDeps(
            audioPlayer = player,
            events = stream.completingAtTerminal(),
            interruptAccepted = false,
        )
        val sink = deps.sink(authFrames, interrupts)

        val feedbackA = CompletableDeferred<VoiceResponse>()
        val turnA = launch(Dispatchers.Default) {
            feedbackA.complete(sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID, speechStartedAtMs = deps.engineSpeechStarted()).feedback)
        }
        org.mockito.kotlin.verify(player, timeout(2_000)).play()
        deps.engineSpeechStarted()
        assertTrue(sink.stopForSpeechOnset(RETAINED_CAPTURE_ID)) // refused: the obligation is held with the REFUSED claim

        // A terminal lands while the refused obligation is still unconsumed.
        stream.tryEmit(CloudRouteEvent.Error(code = "budget_exceeded", message = ""))
        assertEquals("the failure was already reported by the refusal", VoiceResponse.Silent, withTimeout(10_000) { feedbackA.await() })

        // The follow-up still gates, and ITS earcon is the one failure.
        val followUp = sink.routeToCloud("follow-up", playbackContext, admitted = SECOND_WIRE_ID, isLiveGraceTurn = true, speechStartedAtMs = STALE_ONSET_MS)
        assertEquals(VoiceResponse.Earcon(EarconId.ERROR), followUp.feedback)
        assertEquals("the follow-up was never dispatched", 1, authFrames.size)
        withTimeout(10_000) { turnA.join() }
    }

    /**
     * STALE AND FRESH AFTER THE ERROR (on VAD onset times):
     * the interrupt holds the obligation, the error terminal renders its own failure, and
     * then speech started at or before that render is the late tail — discarded silently,
     * including an utterance carried from the EARLIER question speech — while speech that
     * started after the render submits with no interruption report. Extra engine speech
     * starts with nothing playing change nothing: the gate compares the carried onset
     * against the failure's render time.
     */
    @Test
    fun `an utterance carried from speech started at or before the error discards - speech started after submits`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(900L)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val stream = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        stream.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        stream.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
        val deps = CloudRouteSinkBargeInDeps(
            audioPlayer = player,
            events = stream.completingAtTerminal(),
            interruptAccepted = true,
        )
        val sink = deps.sink(authFrames, interrupts)

        val feedbackA = CompletableDeferred<VoiceResponse>()
        val questionOnset = deps.engineSpeechStarted()
        val turnA = launch(Dispatchers.Default) {
            feedbackA.complete(sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID, speechStartedAtMs = questionOnset).feedback)
        }
        org.mockito.kotlin.verify(player, timeout(2_000)).play()
        val onsetEpoch = deps.engineSpeechStarted()
        assertTrue(sink.stopForSpeechOnset(RETAINED_CAPTURE_ID))

        // Terminal first: renders its own failure at its render time (the interrupting
        // onset + 500ms in the harness clock).
        stream.tryEmit(CloudRouteEvent.Error(code = CloudRouteErrorCodes.INTERNAL_ERROR, message = ""))
        assertEquals(VoiceResponse.Earcon(EarconId.ERROR), withTimeout(10_000) { feedbackA.await() })

        // More engine speech starts with nothing playing change nothing: the gate compares
        // the carried onset against the RENDER time, not against the latest speech.
        deps.engineSpeechStarted()
        deps.engineSpeechStarted()

        // The FIRST follow-up consumes the obligation whatever its onset, so the gated case
        // must come first: an utterance carried from the QUESTION's speech — onset below the
        // failure's render time — is the late tail: discarded silently.
        val older = sink.routeToCloud("older utterance", playbackContext, admitted = SECOND_WIRE_ID, speechStartedAtMs = questionOnset)
        assertEquals(VoiceResponse.Silent, older.feedback)
        assertEquals("the late tail never reached the wire", 1, authFrames.size)

        // Speech started after the render: fresh, submits, no interruption report.
        val fresh = sink.routeToCloud("fresh question", playbackContext, admitted = FOURTH_WIRE_ID, speechStartedAtMs = deps.engineSpeechStarted())
        assertEquals("fresh speech after the failure must be dispatched", 2, authFrames.size)
        assertEquals("any error terminal drops the pending correction", null, authFrames[1].interrupts)
        withTimeout(10_000) { turnA.join() }
    }

    /**
     * A BY_TERMINAL DISCARD DOES NOT CLOSE THE WINDOW: a pause can
     * split the interrupting speech into two segments, both started before the error render.
     * The first tail discards and the window STAYS OPEN, so the second tail still compares,
     * still discards silently — and speech that started after the render then submits.
     * (RED before the keep-across-discard fix: the first tail's discard cleared the
     * settlement and the second tail submitted too.)
     */
    @Test
    fun `two pre-render tails both discard - speech started after the error submits`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(800L)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val stream = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        stream.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        stream.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
        val deps = CloudRouteSinkBargeInDeps(
            audioPlayer = player,
            events = stream.completingAtTerminal(),
            interruptAccepted = true,
        )
        val sink = deps.sink(authFrames, interrupts)

        val feedbackA = CompletableDeferred<VoiceResponse>()
        val turnA = launch(Dispatchers.Default) {
            feedbackA.complete(sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID, speechStartedAtMs = deps.engineSpeechStarted()).feedback)
        }
        org.mockito.kotlin.verify(player, timeout(2_000)).play()
        val onsetEpoch = deps.engineSpeechStarted()
        assertTrue(sink.stopForSpeechOnset(RETAINED_CAPTURE_ID))

        stream.tryEmit(CloudRouteEvent.Error(code = CloudRouteErrorCodes.INTERNAL_ERROR, message = ""))
        assertEquals(VoiceResponse.Earcon(EarconId.ERROR), withTimeout(10_000) { feedbackA.await() })

        // First pre-render tail: discards, window stays open.
        val tail1 = sink.routeToCloud("tail one", playbackContext, admitted = SECOND_WIRE_ID, speechStartedAtMs = onsetEpoch)
        assertEquals(VoiceResponse.Silent, tail1.feedback)
        // Second pre-render tail (same speech, split by a pause): STILL discards.
        val tail2 = sink.routeToCloud("tail two", playbackContext, admitted = THIRD_WIRE_ID, speechStartedAtMs = onsetEpoch)
        assertEquals(VoiceResponse.Silent, tail2.feedback)
        assertEquals("neither pre-render tail reached the wire", 1, authFrames.size)

        // Speech started after the render: fresh, submits, no interruption report.
        val fresh = sink.routeToCloud("fresh question", playbackContext, admitted = FOURTH_WIRE_ID, speechStartedAtMs = deps.engineSpeechStarted())
        assertEquals("fresh speech after the failure must be dispatched", 2, authFrames.size)
        assertEquals("any error terminal drops the pending correction", null, authFrames[1].interrupts)
        withTimeout(10_000) { turnA.join() }
    }

    /**
     * A FRESH SUBMIT DOES NOT CLOSE THE WINDOW: the error terminal renders
     * once, a fresh utterance dispatches, and THEN the interrupt's late tail still gates,
     * still compares (its epoch is at or below the recorded one), and still discards
     * silently — the window closed on the discard, not on the fresh utterance's submit.
     * (RED before the release-keeps-the-settlement fix: the fresh submit cleared the
     * obligation and the tail submitted too.)
     */
    @Test
    fun `a fresh utterance dispatching does not close the window - the late tail after it still discards`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(700L)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val stream = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        stream.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        stream.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
        val deps = CloudRouteSinkBargeInDeps(
            audioPlayer = player,
            events = stream.completingAtTerminal(),
            interruptAccepted = true,
        )
        val sink = deps.sink(authFrames, interrupts)

        val feedbackA = CompletableDeferred<VoiceResponse>()
        val turnA = launch(Dispatchers.Default) {
            feedbackA.complete(sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID, speechStartedAtMs = deps.engineSpeechStarted()).feedback)
        }
        org.mockito.kotlin.verify(player, timeout(2_000)).play()
        val onsetEpoch = deps.engineSpeechStarted()
        assertTrue(sink.stopForSpeechOnset(RETAINED_CAPTURE_ID))

        stream.tryEmit(CloudRouteEvent.Error(code = CloudRouteErrorCodes.INTERNAL_ERROR, message = ""))
        assertEquals(VoiceResponse.Earcon(EarconId.ERROR), withTimeout(10_000) { feedbackA.await() })

        // A fresh question dispatches — the window stays open.
        val fresh = sink.routeToCloud("fresh", playbackContext, admitted = SECOND_WIRE_ID, speechStartedAtMs = deps.engineSpeechStarted())
        assertEquals("the fresh question dispatches", 2, authFrames.size)
        assertEquals(null, authFrames[1].interrupts)

        // The interrupting speech's late tail arrives AFTER the fresh question: still gated,
        // still discarded silently.
        val tail = sink.routeToCloud("late tail", playbackContext, admitted = THIRD_WIRE_ID, speechStartedAtMs = onsetEpoch)
        assertEquals(VoiceResponse.Silent, tail.feedback)
        assertEquals("the late tail never reached the wire", 2, authFrames.size)
        withTimeout(10_000) { turnA.join() }
    }

    /**
     * THE BOUND EXPIRY'S TEARDOWN MUST NOT PROVOKE A SECOND FAILURE: when the settlement
     * bound expires with no claim recorded, the gate's discard reports the failure (error
     * earcon) and terminates the predecessor's transport. That terminate makes the transport
     * emit `connection_lost`, whose terminal reaches settleInterruptedTurn — with the claim
     * not recorded first it would speak the error line as a SECOND failure. The gate records
     * BY_SUCCESSOR before clearing/terminating, so the provoked terminal sees "already
     * reported" and stays silent: exactly one failure.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.coroutines.DelicateCoroutinesApi::class)
    @Test
    fun `bound expiry then the provoked connection_lost is exactly one failure - the predecessor stays silent`() = kotlinx.coroutines.test.runTest {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(600L)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        // An OPEN stream that stays silent through the settlement bound: the socket is up
        // but the predecessor's exchange never settles.
        val stream = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        stream.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        stream.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val order = Collections.synchronizedList(mutableListOf<String>())
        val deps = CloudRouteSinkBargeInDeps(audioPlayer = player, events = stream.completingAtTerminal(), interruptAccepted = true)
        val sink = deps.sink(authFrames, interrupts)

        var feedbackA: VoiceResponse? = null
        var feedbackB: VoiceResponse? = null
        val turnA = launch { feedbackA = sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID, speechStartedAtMs = deps.engineSpeechStarted()).feedback }
        runCurrent()
        org.mockito.kotlin.verify(player).play()
        assertTrue(sink.stopForSpeechOnset(RETAINED_CAPTURE_ID))

        val followUp = launch { feedbackB = sink.routeToCloud("follow-up", playbackContext, admitted = SECOND_WIRE_ID, isLiveGraceTurn = true, speechStartedAtMs = STALE_ONSET_MS).feedback }
        // The bound expires in VIRTUAL time: no real waiting.
        testScheduler.advanceTimeBy(3_000)
        testScheduler.runCurrent()
        assertEquals("the bound-expired follow-up reports the discard (error earcon)", VoiceResponse.Earcon(EarconId.ERROR), feedbackB)

        // The teardown's provoked terminal: the terminated transport's exchange ends with the
        // client-authored connection_lost.
        stream.tryEmit(CloudRouteEvent.Error(code = CloudRouteErrorCodes.CONNECTION_LOST, message = ""))
        testScheduler.runCurrent()
        testScheduler.advanceUntilIdle()
        assertEquals(
            "the provoked connection_lost stays silent - the gate's earcon was the one failure",
            VoiceResponse.Silent,
            feedbackA,
        )
        assertEquals("the follow-up was never dispatched", 1, authFrames.size)
    }

    /**
     * PER-SPEECH IDENTITY IS THE PHYSICAL ONSET, NOT WHEN THE FLOW PROCESSED IT: a segment
     * whose speech started during the interrupted turn's recognition raises its VAD onset
     * BEFORE the error renders, but the engine's sequential capture flow only reaches the
     * event after the recognition returns — after the error rendered. The onset stamped at
     * raise (at or before the render) is the failed speech's tail and DISCARDS; the old
     * per-speech counter, bumped when the flow processed the event, would read as speech
     * newer than the failure and wrongly SUBMIT.
     */
    @Test
    fun `a segment whose speech started during the interrupted recognition discards even though its event is processed after the error rendered`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(700L)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val stream = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        stream.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        stream.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
        val deps = CloudRouteSinkBargeInDeps(
            audioPlayer = player,
            events = stream.completingAtTerminal(),
            interruptAccepted = true,
        )
        val sink = deps.sink(authFrames, interrupts)

        val feedbackA = CompletableDeferred<VoiceResponse>()
        val turnA = launch(Dispatchers.Default) {
            feedbackA.complete(sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID, speechStartedAtMs = deps.engineSpeechStarted()).feedback)
        }
        org.mockito.kotlin.verify(player, timeout(2_000)).play()
        // The VAD raises the next segment's onset WHILE the interrupted turn's recognition
        // is in flight; the engine's sequential flow has not processed the event yet.
        val tailOnset = deps.advanceClock()
        assertTrue(sink.stopForSpeechOnset(RETAINED_CAPTURE_ID))
        // The error renders BEFORE that recognition returns.
        stream.tryEmit(CloudRouteEvent.Error(code = CloudRouteErrorCodes.INTERNAL_ERROR, message = ""))
        assertEquals(VoiceResponse.Earcon(EarconId.ERROR), withTimeout(10_000) { feedbackA.await() })

        // The recognition returns and the utterance dispatches carrying the onset stamped at raise.
        val tail = sink.routeToCloud("late tail", playbackContext, admitted = SECOND_WIRE_ID, speechStartedAtMs = tailOnset)
        assertEquals(
            "speech that started at or before the error's render is the failed turn's tail, however late its event was processed",
            VoiceResponse.Silent,
            tail.feedback,
        )
        assertEquals("the tail never reached the wire", 1, authFrames.size)
        withTimeout(10_000) { turnA.join() }
    }

    /**
     * A TURN WITH NO SPEECH EPOCH SUBMITS (matching the iOS lane): a turn the engine
     * raised no SpeechStarted(0L) for carries null and is not the failed turn's tail — it must
     * not be dropped. Every production dispatch stamps the epoch, so null means "no
     * identity to compare", not "stale speech". (RED before the flip: null conservatively
     * never released.)
     */
    @Test
    fun `a follow-up turn with no speech epoch submits`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(700L)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val stream = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        stream.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        stream.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
        val deps = CloudRouteSinkBargeInDeps(
            audioPlayer = player,
            events = stream.completingAtTerminal(),
            interruptAccepted = true,
        )
        val sink = deps.sink(authFrames, interrupts)

        val feedbackA = CompletableDeferred<VoiceResponse>()
        val turnA = launch(Dispatchers.Default) {
            feedbackA.complete(sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID, speechStartedAtMs = deps.engineSpeechStarted()).feedback)
        }
        org.mockito.kotlin.verify(player, timeout(2_000)).play()
        deps.engineSpeechStarted()
        assertTrue(sink.stopForSpeechOnset(RETAINED_CAPTURE_ID))

        stream.tryEmit(CloudRouteEvent.Error(code = CloudRouteErrorCodes.INTERNAL_ERROR, message = ""))
        assertEquals(VoiceResponse.Earcon(EarconId.ERROR), withTimeout(10_000) { feedbackA.await() })

        val noEpoch = sink.routeToCloud("epoch-less turn", playbackContext, admitted = SECOND_WIRE_ID, speechStartedAtMs = null)
        assertEquals("an epoch-less turn is not a tail and must dispatch", 2, authFrames.size)
        assertEquals(null, authFrames[1].interrupts)
        withTimeout(10_000) { turnA.join() }
    }

    /**
     * TERMINAL THEN ONSET (the reverse ordering's reachable shape): after the error terminal
     * the exchange is torn down, so a speech onset during buffered playback takes the
     * pending-report path — NO refusal settlement is created — and the follow-up SUBMITS,
     * carrying the report on its auth frame.
     */
    @Test
    fun `terminal then onset takes the pending-report path and the follow-up submits`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(1200L)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val stream = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        stream.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        stream.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
        val deps = CloudRouteSinkBargeInDeps(
            audioPlayer = player,
            events = stream.completingAtTerminal(),
            interruptAccepted = true,
        )
        val sink = deps.sink(authFrames, interrupts)

        val feedbackA = CompletableDeferred<VoiceResponse>()
        val turnA = launch(Dispatchers.Default) {
            feedbackA.complete(sink.routeToCloud("first", playbackContext, admitted = FIRST_WIRE_ID, speechStartedAtMs = deps.engineSpeechStarted()).feedback)
        }
        org.mockito.kotlin.verify(player, timeout(2_000)).play()

        // Terminal first: renders its own failure, claims the report, tears the socket down.
        stream.tryEmit(CloudRouteEvent.Error(code = "budget_exceeded", message = ""))
        assertEquals(VoiceResponse.Earcon(EarconId.ERROR), withTimeout(10_000) { feedbackA.await() })

        // Onset during buffered playback with the socket gone: report pending, no settlement —
        // NO refused-interrupt settlement is created. The utterance of THAT speech (epoch 2)
        // routes as the follow-up and is NOT gated.
        val onsetEpoch = deps.engineSpeechStarted()
        sink.stopForSpeechOnset(RETAINED_CAPTURE_ID)
        val followUp = sink.routeToCloud("second", playbackContext, admitted = SECOND_WIRE_ID, speechStartedAtMs = onsetEpoch)
        // THE DISCRIMINATOR: a gated discard never dials. Dispatching proves no refused
        // settlement was created; the follow-up's own feedback is its genuine turn outcome
        // against the harness's already-completed stream, not the gate's local failure.
        assertEquals("the follow-up was dispatched after the terminal", 2, authFrames.size)
        assertEquals("and no interrupt frame went out — the socket was already gone", 0, interrupts.size)
        withTimeout(10_000) { turnA.join() }
    }

    @Test
    fun `speech onset while the socket is live stops the answer and sends the interrupt frame`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(1200L)
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        // A live stream the case extends: frames keep arriving after the onset, as they do
        // while the server is still processing the interrupt.
        val stream = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        stream.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        stream.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        val deps = CloudRouteSinkBargeInDeps(
            audioPlayer = player,
            events = stream.completingAtTerminal(),
            interruptAccepted = true,
        )
        val sink = deps.sink(authFrames, interrupts)

        val turnJob = launch(Dispatchers.Default) { sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID) }
        // Synchronise on the frame actually processed: audibility is credited in the same
        // mutex block as the submission, so this wait cannot pass before it.
        org.mockito.kotlin.verify(player, timeout(2_000)).play()

        assertTrue("a playing answer must make the onset barge-in", sink.stopForSpeechOnset(RETAINED_CAPTURE_ID))
        assertEquals(
            "the interrupt frame rides the LIVE socket, addressed to the playing turn",
            listOf(FIRST_WIRE_ID to 1200L),
            interrupts,
        )
        org.mockito.kotlin.verify(player).stopForSpeechInterruption()
        // A later frame, then the turn's terminal: completing the turn PROVES the frame after
        // the onset was consumed by the same collector — no fixed wait for a frame that might
        // not have been read.
        stream.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(3, 4)))
        stream.tryEmit(CloudRouteEvent.Done(0, 0))
        withTimeout(5_000) { turnJob.join() }
        org.mockito.kotlin.verify(player, times(1)).submitFrame(any())
        org.mockito.kotlin.verify(player, times(1)).play()
    }

    /**
     * PATH 2: the socket closed after `done` while buffered audio still played — the onset
     * fires DURING that playback, no frame can carry the fact, and the report rides the next
     * cloud turn's auth frame in the same conversation, surviving a locally handled request
     * driven through the real handler in between.
     */
    @Test
    fun `speech onset during buffered playback after done reports the interruption on the next turn's auth frame`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(750L)
        // The real playback interval the reviewer's finding names: after `done` the turn holds
        // the drain open while buffered audio plays. The onset fires there, and the drain is
        // released IN RESPONSE to the stop — the stop ends the playback wait.
        val drainOpened = CompletableDeferred<Unit>()
        val drainGate = CompletableDeferred<Unit>()
        whenever(player.drainAndAwaitCompletion()).thenAnswer {
            kotlinx.coroutines.runBlocking {
                drainOpened.complete(Unit)
                drainGate.await()
            }
            Completion.Consumed
        }
        whenever(player.stopForSpeechInterruption()).thenAnswer {
            drainGate.complete(Unit)
            kotlin.Unit
        }
        val answerEvents = flowOf(
            CloudRouteEvent.Connected("pcm_s16le@24k"),
            CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)),
            CloudRouteEvent.Done(3, 4),
        )
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val deps = CloudRouteSinkBargeInDeps(audioPlayer = player, events = answerEvents)
        val sink = deps.sink(authFrames, interrupts)

        var first: CloudTurnResult? = null
        val turnJob = launch(Dispatchers.Default) {
            first = sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID)
        }
        withTimeout(5_000) { drainOpened.await() }

        assertTrue("buffered audio is playing — the onset must count as barge-in", sink.stopForSpeechOnset(RETAINED_CAPTURE_ID))
        assertEquals(
            "the socket is gone; the fact must NOT travel on its own frame",
            emptyList<Pair<String, Long?>>(),
            interrupts,
        )
        org.mockito.kotlin.verify(player).stopForSpeechInterruption()
        // The stop releases the drain: the turn ends promptly, with its normal outcome — an
        // INTENTIONAL interruption is not a local playback failure, so no error line or earcon
        // path runs (feedback stays the completed turn's own).
        withTimeout(5_000) { turnJob.join() }
        assertEquals(VoiceResponse.Silent, first?.feedback)
        assertEquals(true, first?.succeeded)

        // A LOCALLY HANDLED request in between, driven through the REAL executor: it reaches the
        // playback sink only and never touches the sink's pending report.
        val playbackSink = mock<VoicePlaybackSink>()
        whenever(playbackSink.pause()).thenReturn(VoiceResponse.Silent)
        val executor = VoicePlaybackIntentExecutor(
            playbackSink = playbackSink,
            effectsSink = mock(),
            volumeSink = mock(),
            sleepSink = mock(),
            chapterSink = mock(),
            bookmarkSink = mock(),
            cloudRouteSink = sink,
            playbackContextProvider = object : PlaybackContextProvider {
                override fun current(): PlaybackContext = playbackContext
            },
            queueSink = mock(),
            playbackQuerySink = mock(),
            statsQuerySink = mock(),
            gracePeriodSignal = mock<au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal>(),
            playbackManager = mock {
                on { playbackStateFlow } doReturn MutableStateFlow(
                    au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState(
                        state = au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState.State.PLAYING,
                        positionMs = 10_000,
                    ),
                )
            },
            playbackContextMonitor = mock(),
        )
        assertEquals(VoiceResponse.Silent, executor.execute(VoiceIntent.Playback.Pause))

        // A follow-up INSIDE the same conversation (a live grace turn resumes the conversation
        // the answer belongs to) carries the report that survived the local request.
        val second = sink.routeToCloud("follow-up", playbackContext, admitted = SECOND_WIRE_ID, isLiveGraceTurn = true, speechStartedAtMs = STALE_ONSET_MS)
        assertEquals(VoiceResponse.Silent, second.feedback)
        assertEquals(
            "the next cloud turn's auth frame carries the pending report",
            CloudTurnFrame.InterruptReport(FIRST_WIRE_ID, 750L),
            authFrames.last().interrupts,
        )
    }

    /** A turn in a NEW conversation takes nothing the abandoned conversation left behind. */
    @Test
    fun `a pending report is dropped when the next turn abandons the conversation`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(750L)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        val answerEvents = flowOf(
            CloudRouteEvent.Connected("pcm_s16le@24k"),
            CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)),
            CloudRouteEvent.Done(3, 4),
        )
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val deps = CloudRouteSinkBargeInDeps(audioPlayer = player, events = answerEvents)
        val sink = deps.sink(authFrames, interrupts)

        sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID)
        assertTrue(sink.stopForSpeechOnset(RETAINED_CAPTURE_ID))
        // The conversation is abandoned: its admission state is forgotten, so the next turn
        // CREATES a new conversation.
        deps.conversationAdmission.reset()

        sink.routeToCloud("next question", playbackContext, admitted = SECOND_WIRE_ID)
        assertEquals(
            "a report must not haunt a conversation the user has left",
            null,
            authFrames.last().interrupts,
        )
    }

    /**
     * The predecessor's terminal must clear only the predecessor's OWN transport: a successor
     * that has already registered its live socket stays live, and a later onset during ITS
     * buffered playback still rides THAT socket.
     */
    @Test
    fun `a successor's live transport survives the predecessor's late done`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(900L)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val order = Collections.synchronizedList(mutableListOf<String>())
        // Each turn's request id gets its own live stream: A's terminal arrives late, after B
        // has already registered its socket.
        val streamA = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        val streamB = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        streamA.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        streamA.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
        streamB.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        streamB.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(5, 6)))
        val streamsByRequest = mapOf(FIRST_WIRE_ID to streamA, SECOND_WIRE_ID to streamB)
        val deps = CloudRouteSinkBargeInDeps(audioPlayer = player, events = flowOf(), interruptAccepted = true)
        val sink = deps.sinkWithFactory { _, _, _ ->
            object : CloudTurnTransport {
                override fun exchange(frame: CloudTurnFrame): Flow<CloudRouteEvent> = kotlinx.coroutines.flow.flow {
                    val auth = frame as CloudTurnFrame.Authenticate
                    order.add("auth:${auth.requestId}")
                    authFrames.add(auth)
                    streamsByRequest.getValue(auth.requestId).collect { emit(it) }
                }
                override fun terminate() {
                    order.add("terminate")
                }
                override fun sendInterrupt(requestId: String, playbackPositionMs: Long?): Boolean {
                    order.add("interrupt:$requestId")
                    interrupts.add(requestId to playbackPositionMs)
                    return true
                }
            }
        }

        val turnA = launch(Dispatchers.Default) { sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID) }
        org.mockito.kotlin.verify(player, timeout(2_000)).play()
        // The successor takes ownership — its socket registers — while A is still collecting.
        val turnB = launch(Dispatchers.Default) {
            sink.routeToCloud("follow-up", playbackContext, admitted = SECOND_WIRE_ID, isLiveGraceTurn = true)
        }
        withTimeout(5_000) {
            while ("auth:$SECOND_WIRE_ID" !in order) delay(10)
        }
        org.mockito.kotlin.verify(player, timeout(2_000).times(2)).play()

        // A's terminal arrives only now — AFTER B's transport is the live one.
        streamA.tryEmit(CloudRouteEvent.Done(3, 4))
        withTimeout(5_000) { turnA.join() }

        // The user speaks during B's buffered playback: the interrupt must ride B's LIVE socket.
        assertTrue("B's answer is playing — the onset must count as barge-in", sink.stopForSpeechOnset(RETAINED_CAPTURE_ID))
        assertEquals(
            "the predecessor's done must not have cleared the successor's live transport",
            listOf(SECOND_WIRE_ID to 900L),
            interrupts,
        )
        // Clean up: B's collector is done with what the assertions needed.
        turnB.cancel()
        withTimeout(5_000) { turnB.join() }
    }

    /**
     * A valid-token turn whose auth send is REJECTED has not reported anything: the pending
     * report must stay pending, and the next turn — whose send is accepted — carries it.
     */
    @Test
    fun `a rejected auth send leaves the pending report for the next turn`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(750L)
        val drainOpened = CompletableDeferred<Unit>()
        val drainGate = CompletableDeferred<Unit>()
        whenever(player.drainAndAwaitCompletion()).thenAnswer {
            kotlinx.coroutines.runBlocking {
                drainOpened.complete(Unit)
                drainGate.await()
            }
            Completion.Consumed
        }
        whenever(player.stopForSpeechInterruption()).thenAnswer {
            drainGate.complete(Unit)
            kotlin.Unit
        }
        val answerEvents = flowOf(
            CloudRouteEvent.Connected("pcm_s16le@24k"),
            CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)),
            CloudRouteEvent.Done(3, 4),
        )
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val deps = CloudRouteSinkBargeInDeps(audioPlayer = player, events = answerEvents)
        var dial = 0
        val sink = deps.sinkWithFactory { _, _, observer ->
            object : CloudTurnTransport {
                override fun exchange(frame: CloudTurnFrame): Flow<CloudRouteEvent> = kotlinx.coroutines.flow.flow {
                    val auth = frame as CloudTurnFrame.Authenticate
                    authFrames.add(auth)
                    dial += 1
                    if (dial == 2) {
                        // The second dial's send is REJECTED: nothing was reported.
                        observer?.onSendResult(auth.requestId, au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransportObserver.SendOutcome.REJECTED)
                        emit(CloudRouteEvent.Error(code = CloudRouteErrorCodes.CONNECTION_LOST, message = ""))
                    } else if (dial > 2) {
                        // Dials 3+ are accepted sends.
                        observer?.onSendResult(auth.requestId, au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransportObserver.SendOutcome.ACCEPTED)
                        emit(CloudRouteEvent.Done(0, 0))
                    } else {
                        answerEvents.collect { emit(it) }
                    }
                }
                override fun terminate() {}
                override fun sendInterrupt(requestId: String, playbackPositionMs: Long?) = false
            }
        }

        val turnJob = launch(Dispatchers.Default) { sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID) }
        withTimeout(5_000) { drainOpened.await() }
        assertTrue(sink.stopForSpeechOnset(RETAINED_CAPTURE_ID))
        withTimeout(5_000) { turnJob.join() }

        // Dial 2: a valid token, but the auth send is rejected — the report must survive.
        sink.routeToCloud("follow-up", playbackContext, admitted = SECOND_WIRE_ID, isLiveGraceTurn = true)
        assertEquals(2, authFrames.size)
        assertEquals("the rejected dial must not have consumed the report", CloudTurnFrame.InterruptReport(FIRST_WIRE_ID, 750L), authFrames[1].interrupts)

        // Dial 3: the send is accepted — this frame carries the report.
        sink.routeToCloud("follow-up two", playbackContext, admitted = SECOND_WIRE_ID, isLiveGraceTurn = true)
        assertEquals(3, authFrames.size)
        assertEquals(
            "the next accepted send carries the report",
            CloudTurnFrame.InterruptReport(FIRST_WIRE_ID, 750L),
            authFrames.last().interrupts,
        )

        // Dial 4: the accepted send REPORTED the report — nothing is pending, so this frame
        // carries none. Both halves of the same rule, pinned.
        sink.routeToCloud("follow-up three", playbackContext, admitted = SECOND_WIRE_ID, isLiveGraceTurn = true)
        assertEquals(4, authFrames.size)
        assertEquals(
            "an accepted send leaves nothing pending for the turn after it",
            null,
            authFrames.last().interrupts,
        )
    }

    /**
     * The terminal's clear must name its OWN transport. Driven deterministically: a fake
     * analytics parks the predecessor's Done handler BEFORE its clear, the successor registers
     * its socket inside that window, and the resumed handler must still clear only the
     * predecessor's own transport — so a later onset during the successor's buffered playback
     * rides the successor's live socket.
     */
    @Test
    fun `a terminal landing inside a successor's registration window clears only its own transport`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(600L)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val order = Collections.synchronizedList(mutableListOf<String>())
        val streamA = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        val streamB = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        streamA.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        streamA.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
        streamB.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        streamB.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(5, 6)))
        // The park: A's Done handler blocks here, BEFORE its transport clear.
        val enteredDone = java.util.concurrent.CountDownLatch(1)
        val releaseDone = java.util.concurrent.CountDownLatch(1)
        val parkingAnalytics = object : CloudRouteAnalytics {
            override fun recordTurn(outcome: String, inputTokens: Int?, outputTokens: Int?) {
                enteredDone.countDown()
                releaseDone.await(10, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        val deps = CloudRouteSinkBargeInDeps(audioPlayer = player, events = flowOf(), interruptAccepted = true, analyticsOverride = parkingAnalytics)
        val sink = deps.sinkWithFactory { _, _, _ ->
            object : CloudTurnTransport {
                override fun exchange(frame: CloudTurnFrame): Flow<CloudRouteEvent> = kotlinx.coroutines.flow.flow {
                    val auth = frame as CloudTurnFrame.Authenticate
                    order.add("auth:${auth.requestId}")
                    authFrames.add(auth)
                    (if (auth.requestId == FIRST_WIRE_ID) streamA else streamB).collect { emit(it) }
                }
                override fun terminate() {
                    order.add("terminate")
                }
                override fun sendInterrupt(requestId: String, playbackPositionMs: Long?): Boolean {
                    order.add("interrupt:$requestId")
                    interrupts.add(requestId to playbackPositionMs)
                    return true
                }
            }
        }

        val turnA = launch(Dispatchers.Default) { runCatching { sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID) } }
        org.mockito.kotlin.verify(player, timeout(2_000)).play()
        // A's terminal arrives and its handler parks before the clear.
        streamA.tryEmit(CloudRouteEvent.Done(3, 4))
        assertTrue("the predecessor's handler must reach its terminal bookkeeping", enteredDone.await(5, java.util.concurrent.TimeUnit.SECONDS))
        // The successor registers its socket INSIDE the parked window.
        val turnB = launch(Dispatchers.Default) { sink.routeToCloud("follow-up", playbackContext, admitted = SECOND_WIRE_ID, isLiveGraceTurn = true) }
        withTimeout(5_000) { while ("auth:$SECOND_WIRE_ID" !in order) delay(10) }
        org.mockito.kotlin.verify(player, timeout(2_000).times(2)).play()
        // Release: the resumed clear must not take the successor's transport.
        releaseDone.countDown()
        withTimeout(5_000) { turnA.join() }
        // The user speaks during B's buffered playback: the interrupt rides B's LIVE socket.
        assertTrue(sink.stopForSpeechOnset(RETAINED_CAPTURE_ID))
        assertEquals(
            "the successor's live transport survived the predecessor's resumed clear",
            listOf(SECOND_WIRE_ID to 600L),
            interrupts,
        )
        turnB.cancel()
        withTimeout(5_000) { turnB.join() }
    }

    /**
     * A turn that fails closed — no token, no auth frame sent — must leave the pending report
     * PENDING: the next turn that actually authenticates carries it.
     */
    @Test
    fun `a fail-closed turn does not lose the pending report`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(750L)
        val drainOpened = CompletableDeferred<Unit>()
        val drainGate = CompletableDeferred<Unit>()
        whenever(player.drainAndAwaitCompletion()).thenAnswer {
            kotlinx.coroutines.runBlocking {
                drainOpened.complete(Unit)
                drainGate.await()
            }
            Completion.Consumed
        }
        whenever(player.stopForSpeechInterruption()).thenAnswer {
            drainGate.complete(Unit)
            kotlin.Unit
        }
        val answerEvents = flowOf(
            CloudRouteEvent.Connected("pcm_s16le@24k"),
            CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)),
            CloudRouteEvent.Done(3, 4),
        )
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        var token: String? = "user_test"
        val deps = CloudRouteSinkBargeInDeps(audioPlayer = player, events = answerEvents, tokenForTurn = { token })
        val sink = deps.sink(authFrames, interrupts)

        val turnJob = launch(Dispatchers.Default) { sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID) }
        withTimeout(5_000) { drainOpened.await() }
        assertTrue(sink.stopForSpeechOnset(RETAINED_CAPTURE_ID))
        withTimeout(5_000) { turnJob.join() }

        // The next turn fails closed: no token, so no auth frame is ever sent. The report was
        // prepared for it — and under the eager take it is consumed into a frame that never goes out.
        token = null
        sink.routeToCloud("follow-up", playbackContext, admitted = SECOND_WIRE_ID, isLiveGraceTurn = true)
        assertEquals(
            "the fail-closed turn sent no auth frame",
            1,
            authFrames.size,
        )

        // The credential is back: the next turn that ACTUALLY authenticates carries the report.
        token = "user_test"
        sink.routeToCloud("follow-up two", playbackContext, admitted = SECOND_WIRE_ID, isLiveGraceTurn = true)
        assertEquals(
            "the report survives the fail-closed turn and rides the next successful auth frame",
            CloudTurnFrame.InterruptReport(FIRST_WIRE_ID, 750L),
            authFrames.last().interrupts,
        )
    }

    /** Nothing is playing: the onset is not barge-in, and nothing is stopped or sent. */
    @Test
    fun `a speech onset with no playing answer changes nothing`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.isPlaying).thenReturn(false)
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val deps = CloudRouteSinkBargeInDeps(audioPlayer = player, events = flowOf())
        val sink = deps.sink(authFrames, interrupts)

        assertEquals(false, sink.stopForSpeechOnset(RETAINED_CAPTURE_ID))
        assertEquals(emptyList<Pair<String, Long?>>(), interrupts)
        org.mockito.kotlin.verify(player, org.mockito.kotlin.never()).stopForSpeechInterruption()
    }

    /**
     * SETTLEMENT: a follow-up cloud request after a live-socket interruption waits for the
     * interrupted turn's terminal before registering — registering would cancel that turn and
     * close its socket before the server's acknowledgement.
     */
    @Test
    fun `a follow-up cloud turn waits for the interrupted predecessor's terminal before dispatching`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(900L)
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val order = Collections.synchronizedList(mutableListOf<String>())
        // A live stream the case controls: the predecessor's terminal is HELD BACK until the
        // case releases it, so the successor must provably wait for it.
        val stream = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        stream.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        stream.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
        val deps = CloudRouteSinkBargeInDeps(
            audioPlayer = player,
            events = stream.completingAtTerminal(),
            interruptAccepted = true,
        )
        val sink = deps.sink(authFrames, interrupts, order)

        val predecessor = launch(Dispatchers.Default) { sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID) }
        org.mockito.kotlin.verify(player, timeout(2_000)).play()
        assertTrue(sink.stopForSpeechOnset(RETAINED_CAPTURE_ID))

        val successor = launch(Dispatchers.Default) {
            sink.routeToCloud("follow-up", playbackContext, admitted = SECOND_WIRE_ID, isLiveGraceTurn = true)
        }
        // ABSENCE, bounded: while the terminal is withheld, no successor auth may appear.
        delay(500)
        assertEquals(
            "the successor must not dispatch while the interrupted turn's terminal is outstanding",
            1,
            authFrames.size,
        )

        // The terminal arrives: the settlement releases, and the successor dispatches.
        stream.tryEmit(CloudRouteEvent.Done(0, 0, CloudRouteEvent.Outcome.Interrupted))
        val releaseStart = System.nanoTime()
        withTimeout(5_000) {
            while (authFrames.size < 2) delay(20)
        }
        val releaseMs = (System.nanoTime() - releaseStart) / 1_000_000
        assertTrue(
            "the terminal must release the successor well inside the 3000 ms bound (took $releaseMs ms)",
            releaseMs < 1_500,
        )
        withTimeout(5_000) {
            predecessor.join()
            successor.join()
        }
        assertEquals(
            "ordering: the predecessor's exchange, the interrupt, the terminal, then the successor's dispatch",
            listOf("auth:$FIRST_WIRE_ID", "interrupt:$FIRST_WIRE_ID", "auth:$SECOND_WIRE_ID"),
            order,
        )
        assertEquals(
            "the settled correction still rides the successor's auth frame so the server's history is fixed before model input",
            CloudTurnFrame.InterruptReport(FIRST_WIRE_ID, 900L),
            authFrames.last().interrupts,
        )
    }

    /**
     * A REFUSED interrupt is never a settlement: the held follow-up is discarded with a local
     * generic failure and never dispatched.
     */
    @Test
    fun `a refused interrupt discards the held follow-up without dispatching it`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(600L)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        val stream = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        stream.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        stream.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val deps = CloudRouteSinkBargeInDeps(audioPlayer = player, events = stream.completingAtTerminal(), interruptAccepted = false)
        val sink = deps.sink(authFrames, interrupts)

        val predecessor = launch(Dispatchers.Default) { sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID) }
        org.mockito.kotlin.verify(player, timeout(2_000)).play()
        assertTrue(sink.stopForSpeechOnset(RETAINED_CAPTURE_ID))

        val successor = sink.routeToCloud("follow-up", playbackContext, admitted = SECOND_WIRE_ID, isLiveGraceTurn = true, speechStartedAtMs = STALE_ONSET_MS)
        assertEquals(
            "a refused interrupt is not a settlement: the follow-up reports local generic failure",
            false,
            successor.succeeded,
        )
        assertEquals(VoiceResponse.Earcon(EarconId.ERROR), successor.feedback)
        assertEquals(
            "the refused follow-up must never reach the wire",
            1,
            authFrames.size,
        )
        stream.tryEmit(CloudRouteEvent.Done(0, 0))
        withTimeout(5_000) { predecessor.join() }
        assertEquals(
            "the refused predecessor still ends with its own terminal; no follow-up frame ever carried the report",
            1,
            authFrames.size,
        )
        assertEquals(
            "the transport attempted the interrupt once — the refusal — and nothing else went out",
            listOf(FIRST_WIRE_ID to 600L),
            interrupts,
        )
    }

    /**
     * An `error` terminal instead of the interrupted `done` is not a settlement either: the
     * exchange was never recorded, so the follow-up is discarded AND the pending correction
     * is dropped with the history it would have corrected.
     */
    @Test
    fun `an error terminal discards the held follow-up and drops the pending correction`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(600L)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        val stream = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        stream.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        stream.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val deps = CloudRouteSinkBargeInDeps(audioPlayer = player, events = stream.completingAtTerminal(), interruptAccepted = true)
        val sink = deps.sink(authFrames, interrupts)

        val predecessor = launch(Dispatchers.Default) { sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID) }
        org.mockito.kotlin.verify(player, timeout(2_000)).play()
        assertTrue(sink.stopForSpeechOnset(RETAINED_CAPTURE_ID))

        var successor: CloudTurnResult? = null
        val followUp = launch(Dispatchers.Default) {
            successor = sink.routeToCloud("follow-up", playbackContext, admitted = SECOND_WIRE_ID, isLiveGraceTurn = true, speechStartedAtMs = STALE_ONSET_MS)
        }
        delay(300)
        assertEquals("no dispatch while settlement is outstanding", 1, authFrames.size)
        stream.tryEmit(CloudRouteEvent.Error("internal_error", "exchange could not be recorded"))
        withTimeout(5_000) {
            predecessor.join()
            followUp.join()
        }
        assertEquals(
            "an unrecorded exchange is not a settlement: the follow-up reports local generic failure",
            false,
            successor?.succeeded,
        )
        assertEquals(
            "the error terminal means the successor's own exchange never ran",
            1,
            authFrames.size,
        )
        assertEquals(
            "the exchange was never recorded, so the pending correction is dropped with it",
            null,
            authFrames.last().interrupts,
        )
    }

    /**
     * The REAL transport loss arrives as an `Error(connection_lost)`: the follow-up is
     * discarded, and the correction is DROPPED with it like after any error terminal — the
     * client cannot tell whether the exchange was stored, so the report is stale. Only a
     * genuine refusal keeps its report.
     */
    @Test
    fun `a connection_lost terminal discards the follow-up and drops the correction`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(600L)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        val stream = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        stream.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        stream.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
        // A lost transport ENDS its exchange at the loss; the retry dials a NEW transport whose
        // exchange is a fresh socket: Connected, then Done once the retry has authenticated.
        // The first transport's events are relayed FINITELY (the three emissions that exist,
        // ending at the connection_lost terminal): a channelFlow cancelled from outside raced
        // the relay and could end the exchange before the terminal was delivered, making the
        // report drop this test asserts nondeterministically skip.
        val lossRelay = kotlinx.coroutines.flow.flow { emitAll(stream.take(3)) }
        val retryStream = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        var dialCount = 0
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val order = Collections.synchronizedList(mutableListOf<String>())
        val factory: ((String, okhttp3.OkHttpClient, au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransportObserver?) -> au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransport) =
            { _, _, _ ->
                dialCount += 1
                RecordingTransport(if (dialCount == 1) lossRelay else retryStream.completingAtTerminal(), authFrames, interrupts, order, interruptAccepted = true)
            }
        val sink = CloudRouteSinkBargeInDeps(audioPlayer = player, events = kotlinx.coroutines.flow.emptyFlow(), interruptAccepted = true)
            .let { deps ->
                CloudRouteSink(
                    resolveBaseUrl = { "https://cloud.example.com" },
                    tokenProvider = object : CloudTokenProviding {
                        override suspend fun currentToken(): String? = "user_test"
                    },
                    playbackSink = mock<VoicePlaybackSink>(),
                    fingerprintTimingManager = mock<FingerprintTimingManager>(),
                    playbackContextProvider = object : PlaybackContextProvider {
                        override fun current(): PlaybackContext = playbackContext
                    },
                    conversationAdmission = deps.conversationAdmission,
                    cloudPlaybackContextState = CloudPlaybackContextState(),
                    analytics = mock<CloudRouteAnalytics>(),
                    templateResolver = SpokenTemplateResolver(emptyMap()),
                    currentLocale = { java.util.Locale.ENGLISH },
                    isHostPlaying = { true },
                    elapsedNowMs = { deps.sinkElapsedNowMs() },
                    onsetClockNowMs = { deps.sinkElapsedNowMs() },
                    currentPlaybackPositionMs = { 50_000 },
                    audioPlayer = player,
                    transportFactory = factory,
                )
            }

        val predecessor = launch(Dispatchers.Default) { sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID) }
        org.mockito.kotlin.verify(player, timeout(2_000)).play()
        assertTrue(sink.stopForSpeechOnset(RETAINED_CAPTURE_ID))
        stream.tryEmit(CloudRouteEvent.Error(CloudRouteErrorCodes.CONNECTION_LOST, "socket dropped"))
        withTimeout(5_000) { predecessor.join() }

        val successor = sink.routeToCloud("follow-up", playbackContext, admitted = SECOND_WIRE_ID, isLiveGraceTurn = true, speechStartedAtMs = STALE_ONSET_MS)
        assertEquals(
            "a lost transport is not a settlement: the follow-up reports local generic failure",
            false,
            successor.succeeded,
        )
        assertEquals(
            "the lost-transport follow-up never reaches the wire",
            1,
            authFrames.size,
        )
        // The correction survives: a later explicit user request in the SAME conversation —
        // one the gate no longer holds — carries it on its auth frame.
        val retryId = "6f9619ff-8b86-d011-b42d-00c04fc964fd"
        var retry: CloudTurnResult? = null
        val retryJob = launch(Dispatchers.Default) { retry = sink.routeToCloud("retry", playbackContext, admitted = retryId, isLiveGraceTurn = true) }
        withTimeout(5_000) {
            while (authFrames.size < 2) kotlinx.coroutines.delay(10)
        }
        retryStream.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        retryStream.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
        org.mockito.kotlin.verify(player, timeout(2_000).times(2)).play()
        retryStream.tryEmit(CloudRouteEvent.Done(0, 0))
        retryJob.join()
        assertEquals(VoiceResponse.Silent, retry?.feedback)
        assertEquals(
            "a connection_lost drops the pending report, like any error terminal",
            null,
            authFrames.last().interrupts,
        )
    }

    /**
     * A transport LOSS that lands BEFORE any follow-up exists still gates the follow-up that
     * comes later: the failed obligation persists until consumed.
     */
    @Test
    fun `a transport loss before any follow-up persists and discards the later follow-up`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(600L)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        // The turn runs on a live stream the case DROPS without a terminal — a lost transport.
        // A hot stream only ends when something ENDS it: a dropped socket's exchange closes the
        // flow, so the fake ends its relay when the loss lands, not on the next emission.
        val stream = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        stream.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        stream.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
        val loss = CompletableDeferred<Unit>()
        val events = kotlinx.coroutines.flow.channelFlow {
            val relay = launch { stream.collect { send(it) } }
            loss.await()
            relay.cancel()
        }
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val deps = CloudRouteSinkBargeInDeps(audioPlayer = player, events = events, interruptAccepted = true)
        val sink = deps.sink(authFrames, interrupts)

        val predecessor = launch(Dispatchers.Default) { sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID) }
        org.mockito.kotlin.verify(player, timeout(2_000)).play()
        assertTrue(sink.stopForSpeechOnset(RETAINED_CAPTURE_ID))
        // The loss lands AFTER the interrupt: the exchange ends without a terminal.
        loss.complete(Unit)
        withTimeout(5_000) { predecessor.join() }
        // The failure has already landed. Only NOW does the follow-up arrive.
        val successor = sink.routeToCloud("follow-up", playbackContext, admitted = SECOND_WIRE_ID, isLiveGraceTurn = true, speechStartedAtMs = STALE_ONSET_MS)
        assertEquals(
            "a persisted failure gates the follow-up that arrives after it",
            false,
            successor.succeeded,
        )
        assertEquals(VoiceResponse.Earcon(EarconId.ERROR), successor.feedback)
        assertEquals(
            "the lost-transport follow-up never reaches the wire",
            1,
            authFrames.size,
        )
    }

    /**
     * An open socket that stays SILENT through the settlement bound is a failure too: the
     * follow-up is discarded without dispatching, and the silent transport is terminated.
     * Virtual time advances the bound.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `a silent socket through the settlement bound discards the follow-up and terminates the transport`() = kotlinx.coroutines.test.runTest {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(600L)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        // An OPEN stream that never emits a terminal: the socket stays up and silent.
        val stream = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        stream.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        stream.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val order = Collections.synchronizedList(mutableListOf<String>())
        val deps = CloudRouteSinkBargeInDeps(audioPlayer = player, events = stream, interruptAccepted = true)
        val sink = deps.sink(authFrames, interrupts, order)

        val predecessor = launch { sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID) }
        runCurrent()
        org.mockito.kotlin.verify(player).play()
        assertTrue(sink.stopForSpeechOnset(RETAINED_CAPTURE_ID))

        var successor: CloudTurnResult? = null
        val followUp = launch { successor = sink.routeToCloud("follow-up", playbackContext, admitted = SECOND_WIRE_ID, isLiveGraceTurn = true, speechStartedAtMs = STALE_ONSET_MS) }
        // The bound expires in VIRTUAL time: no real waiting.
        testScheduler.advanceTimeBy(3_000)
        testScheduler.runCurrent()
        assertEquals(
            "a bound-expired settlement is a failure: the follow-up reports local generic failure",
            false,
            successor?.succeeded,
        )
        assertEquals(VoiceResponse.Earcon(EarconId.ERROR), successor?.feedback)
        assertEquals(
            "the silent-socket follow-up never reaches the wire",
            1,
            authFrames.size,
        )
        assertTrue(
            "the silent transport is terminated, not left open",
            "terminate" in order,
        )
        predecessor.cancel()
        followUp.cancel()
    }

    /** The transport's exchange must start while the hold's pause is still
     *  parked: the connect never waits on the pause -- only playback-touching handling does. */
    @Test
    fun `the route's exchange starts before the hold's pause settles`() = runBlocking<Unit> {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        val hostPaused = java.util.concurrent.atomic.AtomicBoolean(false)
        val pauseGate = CompletableDeferred<Unit>()
        val delegateSink = mock<VoicePlaybackSink>()
        whenever(delegateSink.resume(org.mockito.kotlin.anyOrNull())).thenAnswer {
            EpisodeOperationResult.Accepted("episode-id", null)
        }
        val playbackSink = HangingPauseSink(delegateSink, hostPaused, pauseGate)
        val deps = CloudRouteSinkBargeInDeps(
            audioPlayer = player,
            events = flowOf(
                CloudRouteEvent.Connected("pcm_s16le@24k"),
                CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)),
                CloudRouteEvent.Done(1, 1),
            ),
            playbackSinkOverride = playbackSink,
            hostPlaying = { !hostPaused.get() },
        )
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val order = java.util.concurrent.CopyOnWriteArrayList<String>()
        val sink = deps.sink(authFrames, interrupts, order)
        withTimeout(10_000) {
            val turn = launch(Dispatchers.Default) {
                sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID)
            }
            // The exchange's auth frame is the transport's connect: it must appear while the
            // pause is still parked inside its deadline.
            while (authFrames.isEmpty()) kotlinx.coroutines.delay(10)
            assertTrue(
                "the connect must not wait on the pause: the exchange started (auth=${authFrames.size}) " +
                    "while the pause is still parked (gate done=${pauseGate.isCompleted})",
                !pauseGate.isCompleted,
            )
            pauseGate.complete(Unit)
            turn.join()
        }
    }

    /** A barge-in over an answer whose episode was ALREADY paused (no hold was
     *  taken) must not strand a stale handover: a later question's fresh hold must still release. */
    @Test
    fun `a barge-in with no hold to hand over leaves no stale marker and a later hold releases`() = runBlocking<Unit> {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        whenever(player.playbackPositionMs()).thenReturn(4_000L)
        val hostPaused = java.util.concurrent.atomic.AtomicBoolean(false)
        val delegateSink = mock<VoicePlaybackSink>()
        val resumes = java.util.concurrent.atomic.AtomicInteger(0)
        whenever(delegateSink.resume(org.mockito.kotlin.anyOrNull())).thenAnswer {
            resumes.incrementAndGet()
            EpisodeOperationResult.Accepted("episode-id", null)
        }
        val playbackSink = HangingPauseSink(delegateSink, hostPaused, kotlinx.coroutines.CompletableDeferred())
        val deps = CloudRouteSinkBargeInDeps(
            audioPlayer = player,
            events = flowOf(
                CloudRouteEvent.Connected("pcm_s16le@24k"),
                CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)),
                CloudRouteEvent.Done(1, 1),
            ),
            playbackSinkOverride = playbackSink,
            hostPlaying = { !hostPaused.get() },
        )
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val order = java.util.concurrent.CopyOnWriteArrayList<String>()
        val sink = deps.sink(authFrames, interrupts, order)
        withTimeout(15_000) {
            // Turn A: episode playing, hold taken and released normally at the turn's end.
            sink.routeToCloud("first question", playbackContext, admitted = FIRST_WIRE_ID)
            // The user pauses the episode themselves; the ANSWER keeps playing.
            hostPaused.set(true)
            // Turn B: no hold is taken (the episode is not playing). Speech barge-ins the answer.
            val b = launch(Dispatchers.Default) { sink.routeToCloud("second question", playbackContext, admitted = SECOND_WIRE_ID) }
            while (!sink.stopForSpeechOnset(RETAINED_CAPTURE_ID)) kotlinx.coroutines.delay(10)
            hostPaused.set(false)
            b.join()
            // Turn C: the episode is playing again, so a FRESH hold is taken; it must release
            // normally at the turn's end -- a stale handover marker would strand it paused.
            sink.routeToCloud("third question", playbackContext, admitted = FIRST_WIRE_ID)
        }
        assertTrue(
            "the later hold must release at its turn's end (resumes=$resumes)",
            resumes.get() >= 1,
        )
    }

    /** A SharedFlow that COMPLETES at Done: the collector must end its turn there. */
    private fun completingStream(): Pair<MutableSharedFlow<CloudRouteEvent>, kotlinx.coroutines.flow.Flow<CloudRouteEvent>> {
        val buffer = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        val stream = buffer.transformWhile {
            emit(it)
            it !is CloudRouteEvent.Done
        }
        return buffer to stream
    }

    /** Shared rig: an answer playing, held; speech onset barge-ins it; A's terminal follows. */
    private suspend fun handedOverRig(
        interruptAccepted: Boolean,
        streamA: kotlinx.coroutines.flow.Flow<CloudRouteEvent>,
    ): Triple<CloudRouteSink, VoicePlaybackSink, java.util.concurrent.atomic.AtomicInteger> {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(50_000L)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        val playbackSink = mock<VoicePlaybackSink>()
        val resumes = java.util.concurrent.atomic.AtomicInteger()
        val hostPaused = java.util.concurrent.atomic.AtomicBoolean(false)
        whenever(playbackSink.pauseAsHold(org.mockito.kotlin.anyOrNull())).thenAnswer {
            hostPaused.set(true)
            VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        whenever(playbackSink.resume(org.mockito.kotlin.anyOrNull())).thenAnswer {
            resumes.incrementAndGet()
            EpisodeOperationResult.Accepted("episode-id", null)
        }
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val order = Collections.synchronizedList(mutableListOf<String>())
        val deps = CloudRouteSinkBargeInDeps(
            audioPlayer = player,
            events = kotlinx.coroutines.flow.emptyFlow(),
            playbackSinkOverride = playbackSink,
            hostPlaying = { !hostPaused.get() },
        )
        var dials = 0
        val sink = deps.sinkWithFactory { _, _, _ ->
            val n = dials++
            if (n == 0) {
                RecordingTransport(streamA, authFrames, interrupts, order, interruptAccepted)
            } else {
                RecordingTransport(kotlinx.coroutines.flow.flowOf(CloudRouteEvent.Connected("pcm_s16le@24k"), CloudRouteEvent.Done(1, 1)), authFrames, interrupts, order, interruptAccepted)
            }
        }
        return Triple(sink, playbackSink, resumes)
    }

    /** Dispatches a successor turn the way the engine does: prepared WITH the retained capture,
     *  so the registration can bind the claim to its own turn (adoption is capture-matched). */
    private suspend fun CloudRouteSink.dispatchRetainedTurn(
        request: String,
        isLiveGraceTurn: Boolean = false,
    ): VoiceResponse {
        val prepared = prepareTurn(
            request = request,
            context = playbackContext,
            isLiveGraceTurn = isLiveGraceTurn,
            capturedOrigin = null,
            isWakeOriginated = false,
            hint = null,
            // THE ADMITTED IDENTITY: prepareTurn carries it as the turn's wire id.
            logicalRequestId = SECOND_WIRE_ID,
            isRetry = false,
            sourceLanguage = null,
            speechStartedAtMs = null,
            captureId = RETAINED_CAPTURE_ID,
        ) ?: error("prepare refused for successor")
        return dispatchPrepared(prepared).feedback
    }

    /** (voice-intents.md, "A barge-in takes over the hold") A barge-in hands the hold to the retained utterance: the next CLOUD turn adopts
     *  it, no resume happens in between, and the hold is released at THAT turn's end. */
    @Test
    fun `a barge-in hands the hold to the next turn, which releases it at its own end`() = runBlocking<Unit> {
        val (bufferA, streamA) = completingStream()
        val (sink, _, resumes) = handedOverRig(interruptAccepted = true, streamA)
        withTimeout(5_000) {
            val a = launch(Dispatchers.Default) { sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID) }
            bufferA.emit(CloudRouteEvent.Connected("pcm_s16le@24k"))
            bufferA.emit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
            while (!sink.stopForSpeechOnset(RETAINED_CAPTURE_ID)) kotlinx.coroutines.delay(10)
            bufferA.emit(CloudRouteEvent.Done(3, 4, CloudRouteEvent.Outcome.Interrupted))
            a.join()

            assertEquals("the interrupted turn releases NOTHING; the handover holds", 0, resumes.get())

            // The retained utterance's dispatch claims the waiting hold at its entry (the engine's
            // invokeHandler), then registers, adopting it (adoption is capture-matched), and
            // commits -- the hold is released at ITS end.
            assertTrue("the dispatch claims the waiting handover", sink.claimHandedOverHold(RETAINED_CAPTURE_ID))
            val successor = sink.dispatchRetainedTurn("follow-up", isLiveGraceTurn = true)
            assertEquals(VoiceResponse.Silent, successor)
        }
        assertEquals("the hold is released ONCE, at the adopted turn's end", 1, resumes.get())
    }

    /** (voice-intents.md, "A barge-in takes over the hold") The retained utterance is NOT dispatched to the cloud: the coordinator's single
     *  release point ends the handed-over hold, exactly once. */
    @Test
    fun `the coordinator's release ends a handed-over hold once`() = runBlocking<Unit> {
        val (bufferA, streamA) = completingStream()
        val (sink, _, resumes) = handedOverRig(interruptAccepted = true, streamA)
        withTimeout(5_000) {
            val a = launch(Dispatchers.Default) { sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID) }
            bufferA.emit(CloudRouteEvent.Connected("pcm_s16le@24k"))
            bufferA.emit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
            while (!sink.stopForSpeechOnset(RETAINED_CAPTURE_ID)) kotlinx.coroutines.delay(10)
            bufferA.emit(CloudRouteEvent.Done(3, 4, CloudRouteEvent.Outcome.Interrupted))
            a.join()
        }
        sink.releaseHandedOverHold(RETAINED_CAPTURE_ID)
        assertEquals("one release for the handed-over hold", 1, resumes.get())
        sink.releaseHandedOverHold(RETAINED_CAPTURE_ID)
        assertEquals("a second release is a no-op", 1, resumes.get())
    }

    /** The WAITING hold is bound to the ONSET capture's own id: a release
     *  naming a DIFFERENT capture (an old session's late stop) is a no-op; only the hold's own
     *  capture frees it. */
    @Test
    fun `a release naming a different capture cannot free the waiting hold`() = runBlocking<Unit> {
        val (bufferA, streamA) = completingStream()
        val (sink, _, resumes) = handedOverRig(interruptAccepted = true, streamA)
        val onsetCaptureId = java.util.UUID.randomUUID()
        withTimeout(5_000) {
            val a = launch(Dispatchers.Default) { sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID) }
            bufferA.emit(CloudRouteEvent.Connected("pcm_s16le@24k"))
            bufferA.emit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
            while (!sink.stopForSpeechOnset(onsetCaptureId)) kotlinx.coroutines.delay(10)
            bufferA.emit(CloudRouteEvent.Done(3, 4, CloudRouteEvent.Outcome.Interrupted))
            a.join()
        }
        // An OLD SESSION's late release names ITS capture, not this onset's: the hold survives.
        sink.releaseHandedOverHold(RETAINED_CAPTURE_ID)
        assertEquals("the wrong capture's release frees NOTHING", 0, resumes.get())
        // The hold's own capture's release frees it, exactly once.
        sink.releaseHandedOverHold(onsetCaptureId)
        assertEquals("the hold's own capture frees it, once", 1, resumes.get())
    }

    /** The claim belongs to the turn that registered after it: a
     *  CANCELLED predecessor (or a terminal landing while the successor is between claim and
     *  commitment) must not release the successor's hold -- no resume between the answers, one
     *  resume at the successor's end. */
    @Test
    fun `a cancelled predecessor does not release the successor's claimed hold`() = runBlocking<Unit> {
        val (bufferA, streamA) = completingStream()
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(50_000L)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        val playbackSink = mock<VoicePlaybackSink>()
        val resumes = java.util.concurrent.atomic.AtomicInteger()
        val hostPaused = java.util.concurrent.atomic.AtomicBoolean(false)
        whenever(playbackSink.pauseAsHold(org.mockito.kotlin.anyOrNull())).thenAnswer {
            hostPaused.set(true)
            VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        whenever(playbackSink.resume(org.mockito.kotlin.anyOrNull())).thenAnswer {
            resumes.incrementAndGet()
            EpisodeOperationResult.Accepted("episode-id", null)
        }
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val order = Collections.synchronizedList(mutableListOf<String>())
        val bCanFinish = kotlinx.coroutines.CompletableDeferred<Unit>()
        val deps = CloudRouteSinkBargeInDeps(
            audioPlayer = player,
            events = kotlinx.coroutines.flow.emptyFlow(),
            playbackSinkOverride = playbackSink,
            hostPlaying = { !hostPaused.get() },
        )
        var dials = 0
        val sink = deps.sinkWithFactory { _, _, _ ->
            if (dials++ == 0) {
                RecordingTransport(streamA, authFrames, interrupts, order, interruptAccepted = true)
            } else {
                RecordingTransport(
                    kotlinx.coroutines.flow.flow {
                        emit(CloudRouteEvent.Connected("pcm_s16le@24k"))
                        emit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
                        bCanFinish.await()
                        emit(CloudRouteEvent.Done(1, 1))
                    },
                    authFrames,
                    interrupts,
                    order,
                    interruptAccepted = true,
                )
            }
        }
        withTimeout(10_000) {
            val a = launch(Dispatchers.Default) { sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID) }
            bufferA.emit(CloudRouteEvent.Connected("pcm_s16le@24k"))
            bufferA.emit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
            while (!sink.stopForSpeechOnset(RETAINED_CAPTURE_ID)) kotlinx.coroutines.delay(10)
            bufferA.emit(CloudRouteEvent.Done(3, 4, CloudRouteEvent.Outcome.Interrupted))
            // A's dispatch claims at its entry...
            assertTrue("the dispatch claims the waiting handover", sink.claimHandedOverHold(RETAINED_CAPTURE_ID))
            // ...and B registers, ADOPTING the claim (and cancelling A).
            val b = launch(Dispatchers.Default) { sink.dispatchRetainedTurn("follow-up") }
            while (authFrames.size < 2) kotlinx.coroutines.delay(10)
            // A's late end -- its finally would release -- must not touch B's claim.
            sink.releaseHandedOverHold(RETAINED_CAPTURE_ID)
            assertEquals("no resume before B's answer: A's release is a no-op against B's claim", 0, resumes.get())
            bCanFinish.complete(Unit)
            b.join()
            a.join()
        }
        assertEquals("the successor releases the hold ONCE, at its end", 1, resumes.get())
    }

    /** A cloud dispatch CLAIMS the handed-over hold at its
     *  entry; a release for the retained capture that arrives while the dispatch is still in
     *  flight (commitment delayed past the capture's end) must NOT hand the player back
     *  mid-answer. The committed turn releases at its own end. */
    @Test
    fun `a claimed dispatch whose commitment is delayed past the capture's end does not resume`() = runBlocking<Unit> {
        val (bufferA, streamA) = completingStream()
        val (sink, _, resumes) = handedOverRig(interruptAccepted = true, streamA)
        withTimeout(10_000) {
            val a = launch(Dispatchers.Default) { sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID) }
            bufferA.emit(CloudRouteEvent.Connected("pcm_s16le@24k"))
            bufferA.emit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
            while (!sink.stopForSpeechOnset(RETAINED_CAPTURE_ID)) kotlinx.coroutines.delay(10)
            bufferA.emit(CloudRouteEvent.Done(3, 4, CloudRouteEvent.Outcome.Interrupted))
            a.join()
            // The dispatch claims synchronously at its entry...
            assertTrue("the dispatch claims the waiting handover", sink.claimHandedOverHold(RETAINED_CAPTURE_ID))
            // ...the retained capture's finally fires while the commitment is still pending...
            sink.releaseHandedOverHold(RETAINED_CAPTURE_ID)
            assertEquals("no resume in between: the claimed dispatch owns the hold", 0, resumes.get())
            // ...and the committed turn adopts the hold, releasing it at its own end.
            sink.dispatchRetainedTurn("follow-up")
        }
        assertEquals("the committed turn releases the hold ONCE, at its end", 1, resumes.get())
    }

    /** A dispatch that dies BEFORE its commitment (claim
     *  refused, prepare failed, transport threw) releases the hold it claimed, exactly once. */
    @Test
    fun `a dispatch refused before commitment releases the claimed hold once`() = runBlocking<Unit> {
        val (bufferA, streamA) = completingStream()
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(50_000L)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        val playbackSink = mock<VoicePlaybackSink>()
        val resumes = java.util.concurrent.atomic.AtomicInteger()
        val hostPaused = java.util.concurrent.atomic.AtomicBoolean(false)
        whenever(playbackSink.pauseAsHold(org.mockito.kotlin.anyOrNull())).thenAnswer {
            hostPaused.set(true)
            VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        whenever(playbackSink.resume(org.mockito.kotlin.anyOrNull())).thenAnswer {
            resumes.incrementAndGet()
            EpisodeOperationResult.Accepted("episode-id", null)
        }
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val order = Collections.synchronizedList(mutableListOf<String>())
        val deps = CloudRouteSinkBargeInDeps(
            audioPlayer = player,
            events = kotlinx.coroutines.flow.emptyFlow(),
            playbackSinkOverride = playbackSink,
            hostPlaying = { !hostPaused.get() },
        )
        var dials = 0
        val sink = deps.sinkWithFactory { _, _, _ ->
            if (dials++ == 0) {
                RecordingTransport(streamA, authFrames, interrupts, order, interruptAccepted = true)
            } else {
                RecordingTransport(
                    kotlinx.coroutines.flow.flow {
                        emit(CloudRouteEvent.Connected("pcm_s16le@24k"))
                        throw java.io.IOException("prepare failed before commitment")
                    },
                    authFrames,
                    interrupts,
                    order,
                    interruptAccepted = true,
                )
            }
        }
        withTimeout(10_000) {
            val a = launch(Dispatchers.Default) { sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID) }
            bufferA.emit(CloudRouteEvent.Connected("pcm_s16le@24k"))
            bufferA.emit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
            while (!sink.stopForSpeechOnset(RETAINED_CAPTURE_ID)) kotlinx.coroutines.delay(10)
            bufferA.emit(CloudRouteEvent.Done(3, 4, CloudRouteEvent.Outcome.Interrupted))
            a.join()
            assertTrue("the dispatch claims the waiting handover", sink.claimHandedOverHold(RETAINED_CAPTURE_ID))
            // The dispatch's transport dies before any commitment: the sink's own exit
            // releases the claimed hold. The failure surfaces to the caller; the release
            // happens in the sink's exit path either way.
            runCatching { sink.dispatchRetainedTurn("doomed follow-up") }
            assertEquals("the failed dispatch released the claimed hold", 1, resumes.get())
            sink.releaseHandedOverHold(RETAINED_CAPTURE_ID)
            assertEquals("the engine's later release for the same capture is a no-op", 1, resumes.get())
        }
    }

    /** (voice-intents.md, "A barge-in takes over the hold") A REFUSED interrupt still hands the hold over; the coordinator's release
     *  resumes the episode exactly once. */
    @Test
    fun `a refused interrupt hands the hold over and the coordinator's release resumes once`() = runBlocking<Unit> {
        val (bufferA, streamA) = completingStream()
        val (sink, _, resumes) = handedOverRig(interruptAccepted = false, streamA)
        withTimeout(5_000) {
            val a = launch(Dispatchers.Default) { sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID) }
            bufferA.emit(CloudRouteEvent.Connected("pcm_s16le@24k"))
            bufferA.emit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
            while (!sink.stopForSpeechOnset(RETAINED_CAPTURE_ID)) kotlinx.coroutines.delay(10)
            bufferA.emit(CloudRouteEvent.Done(3, 4, CloudRouteEvent.Outcome.Interrupted))
            a.join()
        }
        sink.releaseHandedOverHold(RETAINED_CAPTURE_ID)
        assertEquals("one release after the refused interrupt's handover", 1, resumes.get())
    }

    /** (deadline) A pause that never settles does not swallow the answer: the turn proceeds and
     *  the release is still owed at the end. */
    @Test
    fun `a hold whose pause never settles does not keep the answer`() = runBlocking<Unit> {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        val hostPaused = java.util.concurrent.atomic.AtomicBoolean(false)
        val pauseGate = CompletableDeferred<Unit>()
        // A REAL suspending fake for the one method under test: a Mockito answer cannot suspend,
        // and blocking the test's only thread would deadlock instead of timing out.
        val delegateSink = mock<VoicePlaybackSink>()
        whenever(delegateSink.resume(org.mockito.kotlin.anyOrNull())).thenAnswer {
            EpisodeOperationResult.Accepted("episode-id", null)
        }
        val playbackSink = HangingPauseSink(delegateSink, hostPaused, pauseGate)
        val deps = CloudRouteSinkBargeInDeps(
            audioPlayer = player,
            events = flowOf(
                CloudRouteEvent.Connected("pcm_s16le@24k"),
                CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)),
                CloudRouteEvent.Done(1, 1),
            ),
            playbackSinkOverride = playbackSink,
            hostPlaying = { !hostPaused.get() },
        )
        val sink = deps.sink(mutableListOf(), mutableListOf())
        withTimeout(15_000) {
            val result = sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID)
            assertEquals("the deadline does not fail the turn", VoiceResponse.Silent, result.feedback)
        }
        org.mockito.kotlin.verify(player, org.mockito.kotlin.atLeastOnce()).play()
        // The hold stays claimed past the deadline, so the release is still owed at the end.
        org.mockito.kotlin.verify(delegateSink).resume("episode-id")
    }

    /** (voice-intents.md, "A barge-in takes over the hold") The retained utterance is a LOCAL command ("skip 30 seconds"): the command's
     *  utterance end is the engine's single release point, and the hold is released exactly once,
     *  AFTER the command -- never during the interrupted turn. */
    @Test
    fun `a local playback command after a barge-in releases the handed-over hold once, after the command`() = runBlocking<Unit> {
        val (bufferA, streamA) = completingStream()
        val (sink, _, resumes) = handedOverRig(interruptAccepted = true, streamA)
        withTimeout(5_000) {
            val a = launch(Dispatchers.Default) { sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID) }
            bufferA.emit(CloudRouteEvent.Connected("pcm_s16le@24k"))
            bufferA.emit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
            while (!sink.stopForSpeechOnset(RETAINED_CAPTURE_ID)) kotlinx.coroutines.delay(10)
            bufferA.emit(CloudRouteEvent.Done(3, 4, CloudRouteEvent.Outcome.Interrupted))
            a.join()
            assertEquals("the interrupted turn releases NOTHING; the handover holds", 0, resumes.get())
            // The local command runs, THEN its utterance end releases the hold (the engine's
            // per-utterance release point calls releaseHandedOverHold on the sink).
            sink.releaseHandedOverHold(RETAINED_CAPTURE_ID)
        }
        assertEquals("one release for the handed-over hold, after the local command", 1, resumes.get())
    }

    /** (voice-intents.md, "A barge-in takes over the hold") The barge-in turns out to be NOISE: the retained utterance is discarded and
     *  the engine's release point fires -- the PLAYING episode resumes exactly once. */
    @Test
    fun `a barge-in that turns out to be noise releases the handed-over hold and the playing episode resumes once`() = runBlocking<Unit> {
        val (bufferA, streamA) = completingStream()
        val (sink, _, resumes) = handedOverRig(interruptAccepted = true, streamA)
        withTimeout(5_000) {
            val a = launch(Dispatchers.Default) { sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID) }
            bufferA.emit(CloudRouteEvent.Connected("pcm_s16le@24k"))
            bufferA.emit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
            while (!sink.stopForSpeechOnset(RETAINED_CAPTURE_ID)) kotlinx.coroutines.delay(10)
            bufferA.emit(CloudRouteEvent.Done(3, 4, CloudRouteEvent.Outcome.Interrupted))
            a.join()
            // The utterance is discarded as noise; the engine's release point fires.
            sink.releaseHandedOverHold(RETAINED_CAPTURE_ID)
        }
        assertEquals("the playing episode resumes exactly once", 1, resumes.get())
    }

    /** (voice-intents.md hold deadline) A pause that never settles past the 3 s deadline must WARN with the request
     *  ID, the episode and the elapsed time, while the answer still plays. */
    @Test
    fun `the hold pause deadline warns with the request, the episode and the elapsed time`() = runBlocking<Unit> {
        val warns = java.util.concurrent.CopyOnWriteArrayList<String>()
        val tree = object : timber.log.Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                if (priority == android.util.Log.WARN) warns += message
            }
        }
        timber.log.Timber.plant(tree)
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Consumed)
        val hostPaused = java.util.concurrent.atomic.AtomicBoolean(false)
        val pauseGate = CompletableDeferred<Unit>()
        val delegateSink = mock<VoicePlaybackSink>()
        whenever(delegateSink.resume(org.mockito.kotlin.anyOrNull())).thenAnswer {
            EpisodeOperationResult.Accepted("episode-id", null)
        }
        val playbackSink = HangingPauseSink(delegateSink, hostPaused, pauseGate)
        val deps = CloudRouteSinkBargeInDeps(
            audioPlayer = player,
            events = flowOf(
                CloudRouteEvent.Connected("pcm_s16le@24k"),
                CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)),
                CloudRouteEvent.Done(1, 1),
            ),
            playbackSinkOverride = playbackSink,
            hostPlaying = { !hostPaused.get() },
        )
        val sink = deps.sink(mutableListOf(), mutableListOf())
        withTimeout(15_000) {
            assertEquals(VoiceResponse.Silent, sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID).feedback)
        }
        val warn = warns.firstOrNull { it.contains("hold pause exceeded") }
        assertTrue(
            "the deadline must warn with the elapsed bound, the request ID and the episode (warns=$warns)",
            warn != null &&
                warn.contains("3000") &&
                warn.contains(FIRST_WIRE_ID.take(8)) &&
                warn.contains("episode-id"),
        )
        org.mockito.kotlin.verify(player, org.mockito.kotlin.atLeastOnce()).play()
        timber.log.Timber.uproot(tree)
    }

    /** The owner releases its hold once even when the drain cannot confirm consumption. */
    @Test
    fun `the current owner releases the hold once when the drain reports Unconsumed`() = runBlocking<Unit> {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.drainAndAwaitCompletion()).thenReturn(Completion.Unconsumed)
        val playbackSink = mock<VoicePlaybackSink>()
        // The REAL pause leaves the host not playing; the mock models that by flipping the state
        // the sink reads, so the hold is taken while playing and released while paused.
        val hostPaused = java.util.concurrent.atomic.AtomicBoolean(false)
        whenever(playbackSink.pauseAsHold(org.mockito.kotlin.anyOrNull())).thenAnswer {
            hostPaused.set(true)
            VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        val deps = CloudRouteSinkBargeInDeps(
            audioPlayer = player,
            events = flowOf(
                CloudRouteEvent.Connected("pcm_s16le@24k"),
                CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)),
                CloudRouteEvent.Done(3, 4),
            ),
            playbackSinkOverride = playbackSink,
            hostPlaying = { !hostPaused.get() },
        )
        val sink = deps.sink(mutableListOf(), mutableListOf())

        withTimeout(5_000) {
            sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID)
        }
        // The release follows the drain, and happens once: the answer's tail is heard before the
        // episode comes back.
        org.mockito.kotlin.inOrder(player, playbackSink) {
            verify(player).drainAndAwaitCompletion()
            // THE RELEASE RESUMES WHAT THE HOLD PAUSED: the episode bound at commitment.
            verify(playbackSink).resume("episode-id")
        }
        org.mockito.kotlin.verify(playbackSink, times(1)).resume("episode-id")
        org.mockito.kotlin.verify(playbackSink, times(1)).pauseAsHold()
    }

    /**
     * THE HANDOFF CONTRACT: while A's drain is HELD (entry signalled from inside the fake), B
     * takes ownership of the paused player. When A's drain is released across that handoff, A must
     * not resume over B; B releases the chain's single hold exactly once for its own turn.
     */
    @Test
    fun `a superseded turn's drain cannot resume under a successor's hold`() = runBlocking<Unit> {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        val drainEntered = CompletableDeferred<Unit>()
        val gateA = CompletableDeferred<Unit>()
        val gateB = CompletableDeferred<Unit>()
        val drains = java.util.concurrent.atomic.AtomicInteger()
        whenever(player.drainAndAwaitCompletion()).thenAnswer {
            // The nested runBlocking is why proving A INSIDE this answer matters: it returns
            // normally to the caller even if the outer job is cancelled.
            val which = drains.incrementAndGet()
            kotlinx.coroutines.runBlocking {
                if (which == 1) drainEntered.complete(Unit)
                (if (which == 1) gateA else gateB).await()
            }
            Completion.Consumed
        }
        val playbackSink = mock<VoicePlaybackSink>()
        val pauses = java.util.concurrent.atomic.AtomicInteger()
        val resumes = java.util.concurrent.atomic.AtomicInteger()
        // Like the real player: the hold pause leaves the host not playing, which is the state the
        // release guard reads.
        val hostPaused = java.util.concurrent.atomic.AtomicBoolean(false)
        whenever(playbackSink.pauseAsHold(org.mockito.kotlin.anyOrNull())).thenAnswer {
            pauses.incrementAndGet()
            hostPaused.set(true)
            VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        whenever(playbackSink.resume(org.mockito.kotlin.anyOrNull())).thenAnswer {
            resumes.incrementAndGet()
            EpisodeOperationResult.Accepted(null, null)
        }

        val eventsA = flowOf(
            CloudRouteEvent.Connected("pcm_s16le@24k"),
            CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)),
            CloudRouteEvent.Done(3, 4),
        )
        // B's stream holds open after its first frame (B remains the registered owner, ducked)
        // and completes at its Done, so B's turn can finish.
        val streamB = MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        val eventsB = streamB.transformWhile {
            emit(it)
            it !is CloudRouteEvent.Done
        }
        var dials = 0
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        val order = Collections.synchronizedList(mutableListOf<String>())
        val deps = CloudRouteSinkBargeInDeps(
            audioPlayer = player,
            events = eventsA,
            playbackSinkOverride = playbackSink,
            hostPlaying = { !hostPaused.get() },
        )
        val sink = deps.sinkWithFactory { _, _, _ ->
            if (dials++ == 0) {
                RecordingTransport(eventsA, authFrames, interrupts, order, interruptAccepted = false)
            } else {
                RecordingTransport(eventsB, authFrames, interrupts, order, interruptAccepted = false)
            }
        }

        var first: kotlinx.coroutines.Job? = null
        var bJob: kotlinx.coroutines.Job? = null
        try {
            first = launch(Dispatchers.Default) { sink.routeToCloud("question a", playbackContext, admitted = FIRST_WIRE_ID) }
            withTimeout(5_000) { drainEntered.await() }
            assertEquals("PREMISE: A is inside its held drain, holding the paused player", 1, pauses.get())

            // B takes ownership while A's drain is still held and ducks at its own first frame:
            // its stream is pre-loaded with connect + first frame, then held open.
            streamB.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
            streamB.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
            bJob = launch(Dispatchers.Default) {
                sink.routeToCloud("question b", playbackContext, admitted = "b2f5e9a1-7c34-4d80-9e11-6a4b8c0d2f35")
            }
            // The hold is the chain's: B inherits the paused player instead of pausing again.
            withTimeout(5_000) { while (dials < 2) delay(25) }

            // A's drain returns ACROSS the handoff: A must not resume over B.
            gateA.complete(Unit)
            withTimeout(5_000) { first.join() }
            assertEquals("a superseded turn's drain must not resume the successor's hold", 0, resumes.get())

            // B finishes its own turn: it reaches its own drain, which is released, and
            // restores exactly once.
            streamB.tryEmit(CloudRouteEvent.Done(3, 4))
            withTimeout(5_000) { while (drains.get() < 2) delay(25) }
            gateB.complete(Unit)
            withTimeout(5_000) { bJob.join() }
            assertEquals("the current owner releases the hold exactly once", 1, resumes.get())
            assertEquals("the hold is taken once for the chain", 1, pauses.get())
        } finally {
            // Cleanup covers EVERY failure point, including a premise failure before B launched.
            gateA.complete(Unit)
            gateB.complete(Unit)
            first?.cancel()
            bJob?.cancel()
        }
    }

    /** A claim whose dispatch is refused BEFORE it registers is not
     *  stranded: the claimed capture's invocation settlement (releaseUnclaimedHandover) hands
     *  the player back, exactly once. */
    @Test
    fun `a claimed hold whose dispatch never registers is released at the capture's invocation end`() = runBlocking<Unit> {
        val (bufferA, streamA) = completingStream()
        val (sink, _, resumes) = handedOverRig(interruptAccepted = true, streamA)
        withTimeout(10_000) {
            val a = launch(Dispatchers.Default) { sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID) }
            bufferA.emit(CloudRouteEvent.Connected("pcm_s16le@24k"))
            bufferA.emit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
            while (!sink.stopForSpeechOnset(RETAINED_CAPTURE_ID)) kotlinx.coroutines.delay(10)
            bufferA.emit(CloudRouteEvent.Done(3, 4, CloudRouteEvent.Outcome.Interrupted))
            a.join()
            // The dispatch claims at its entry, then the dispatcher refuses (prepare refused,
            // superseded, unknown retry): the invocation settles without a registration.
            assertTrue("the dispatch claims the waiting handover", sink.claimHandedOverHold(RETAINED_CAPTURE_ID))
            sink.releaseUnclaimedHandover(RETAINED_CAPTURE_ID)
            assertEquals("the refusal releases the claimed hold", 1, resumes.get())
            sink.releaseUnclaimedHandover(RETAINED_CAPTURE_ID)
            assertEquals("a second settlement release is a no-op", 1, resumes.get())
        }
    }

    /** ONE claim, ONE capture: a registration for ANOTHER capture must
     *  not adopt the claimed hold -- the claim stays the retained capture's, and its settlement
     *  releases it. */
    @Test
    fun `another capture's registration does not adopt the claimed hold`() = runBlocking<Unit> {
        val (bufferA, streamA) = completingStream()
        val (sink, _, resumes) = handedOverRig(interruptAccepted = true, streamA)
        withTimeout(10_000) {
            val a = launch(Dispatchers.Default) { sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID) }
            bufferA.emit(CloudRouteEvent.Connected("pcm_s16le@24k"))
            bufferA.emit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
            while (!sink.stopForSpeechOnset(RETAINED_CAPTURE_ID)) kotlinx.coroutines.delay(10)
            bufferA.emit(CloudRouteEvent.Done(3, 4, CloudRouteEvent.Outcome.Interrupted))
            a.join()
            assertTrue("the retained capture's dispatch claims the hold", sink.claimHandedOverHold(RETAINED_CAPTURE_ID))
            // A DIFFERENT capture's turn prepares and dispatches: its registration must not
            // adopt the claimed hold.
            val prepared = sink.prepareTurn(
                request = "follow-up",
                context = playbackContext,
                isLiveGraceTurn = false,
                capturedOrigin = null,
                isWakeOriginated = false,
                hint = null,
                logicalRequestId = SECOND_WIRE_ID,
                isRetry = false,
                sourceLanguage = null,
                speechStartedAtMs = null,
                captureId = java.util.UUID.randomUUID(),
            ) ?: error("prepare refused for the other capture's turn")
            sink.dispatchPrepared(prepared)
            assertEquals(
                "the other capture's turn released nothing: the claim is not its own",
                0,
                resumes.get(),
            )
            // The retained capture's settlement releases what is still its own.
            sink.releaseUnclaimedHandover(RETAINED_CAPTURE_ID)
            assertEquals("the retained capture's settlement releases the hold", 1, resumes.get())
        }
    }

    /** ONE claim, ONE capture, END TO END: a different capture's cloud turn that COMMITS must
     *  not take a WAITING handed-over hold -- only the retained capture's dispatch does. The
     *  retained capture's release then ends the hold once. */
    @Test
    fun `a committing turn for another capture leaves a waiting handover for the retained capture`() = runBlocking<Unit> {
        val (bufferA, streamA) = completingStream()
        val (sink, _, resumes) = handedOverRig(interruptAccepted = true, streamA)
        withTimeout(10_000) {
            val a = launch(Dispatchers.Default) { sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID) }
            bufferA.emit(CloudRouteEvent.Connected("pcm_s16le@24k"))
            bufferA.emit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
            while (!sink.stopForSpeechOnset(RETAINED_CAPTURE_ID)) kotlinx.coroutines.delay(10)
            bufferA.emit(CloudRouteEvent.Done(3, 4, CloudRouteEvent.Outcome.Interrupted))
            a.join()
            // A DIFFERENT capture's turn prepares and dispatches to completion: its commitment
            // must not take the waiting hold.
            val prepared = sink.prepareTurn(
                request = "follow-up",
                context = playbackContext,
                isLiveGraceTurn = false,
                capturedOrigin = null,
                isWakeOriginated = false,
                hint = null,
                logicalRequestId = SECOND_WIRE_ID,
                isRetry = false,
                sourceLanguage = null,
                speechStartedAtMs = null,
                captureId = java.util.UUID.randomUUID(),
            ) ?: error("prepare refused for the other capture's turn")
            sink.dispatchPrepared(prepared)
            assertEquals(
                "the other capture's committed turn released nothing: the hold is not its own",
                0,
                resumes.get(),
            )
            // The retained capture's end releases the hold it owns.
            sink.releaseHandedOverHold(RETAINED_CAPTURE_ID)
            assertEquals("the retained capture's release ends the hold once", 1, resumes.get())
        }
    }
}

/** Fixture deps mirroring CloudRouteSinkTest's TestDeps, narrowed to what barge-in needs. */
private fun MutableSharedFlow<CloudRouteEvent>.completingAtTerminal(): Flow<CloudRouteEvent> = transformWhile { value ->
    emit(value)
    value !is CloudRouteEvent.Done && value !is CloudRouteEvent.Error
}

/** Fixture deps mirroring CloudRouteSinkTest's TestDeps, narrowed to what barge-in needs. */
private class CloudRouteSinkBargeInDeps(
    private val audioPlayer: CloudAudioPlayer?,
    private val events: Flow<CloudRouteEvent>,
    private val interruptAccepted: Boolean = false,
    /** Read per turn, so a case can fail a turn closed and restore the credential after. */
    val tokenForTurn: () -> String? = { "user_test" },
    private val analyticsOverride: CloudRouteAnalytics? = null,
    /** Override so a case can observe duck/restore focus calls the sink makes. */
    val playbackSinkOverride: VoicePlaybackSink? = null,
    /** Override so a case can spy on admission and pin WHEN a turn reaches the settlement gate. */
    admissionOverride: CloudConversationAdmission? = null,
    /** The host's playing state, read live: a hold test flips it as the mock pause lands. */
    val hostPlaying: () -> Boolean = { true },
    /** The terms-hold signal, for the cases that must (or must not) raise it. */
    var onTermsHold: () -> Unit = {},
) {
    val conversationAdmission = admissionOverride ?: CloudConversationAdmission()

    /**
     * The monotonic clock BOTH the VAD onset stamps and the sink's render read. Each
     * engineSpeechStarted() bumps it by 1s; the render happens 500ms after the last stamped
     * onset — so the interrupting speech (onset = render - 500) is a tail, and speech stamped
     * after the error (onset > render) is fresh.
     */
    private var speechClockMs = 1_000L

    /** The engine's VAD firing: stamps the onset from the same monotonic clock the sink renders against. */
    fun engineSpeechStarted(): Long {
        speechClockMs += 1_000
        return speechClockMs
    }

    /** Time passing on the render clock with no speech: returns the new time for a test to hold as an onset. */
    fun advanceClock(deltaMs: Long = 500): Long {
        speechClockMs += deltaMs
        return speechClockMs
    }

    fun sinkElapsedNowMs(): Long = speechClockMs + 500

    fun sink(
        authFrames: MutableList<CloudTurnFrame.Authenticate>,
        interrupts: MutableList<Pair<String, Long?>>,
        order: MutableList<String> = Collections.synchronizedList(mutableListOf()),
    ): CloudRouteSink {
        val factory: ((String, okhttp3.OkHttpClient, au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransportObserver?) -> au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransport) =
            { _, _, _ -> RecordingTransport(events, authFrames, interrupts, order, interruptAccepted) }
        return sinkWithFactory(factory)
    }

    fun sinkWithFactory(
        factory: (String, okhttp3.OkHttpClient, au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransportObserver?) -> au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransport,
    ): CloudRouteSink = CloudRouteSink(
        resolveBaseUrl = { "https://cloud.example.com" },
        tokenProvider = object : CloudTokenProviding {
            override suspend fun currentToken(): String? = tokenForTurn()
        },
        playbackSink = playbackSinkOverride ?: mock<VoicePlaybackSink>(),
        fingerprintTimingManager = mock<FingerprintTimingManager>(),
        playbackContextProvider = object : PlaybackContextProvider {
            override fun current(): PlaybackContext = playbackContext
        },
        conversationAdmission = conversationAdmission,
        cloudPlaybackContextState = CloudPlaybackContextState(),
        analytics = analyticsOverride ?: mock<CloudRouteAnalytics>(),
        templateResolver = SpokenTemplateResolver(emptyMap()),
        currentLocale = { java.util.Locale.ENGLISH },
        isHostPlaying = hostPlaying,
        elapsedNowMs = { sinkElapsedNowMs() },
        onsetClockNowMs = { sinkElapsedNowMs() },
        currentPlaybackPositionMs = { 50_000 },
        audioPlayer = audioPlayer,
        transportFactory = factory,
        onTermsHoldEncountered = { onTermsHold() },
    )
}

/** Delegates to a mock, except the hold pause: it suspends until released (a wedged pause). */
private class HangingPauseSink(
    private val delegate: VoicePlaybackSink,
    private val hostPaused: java.util.concurrent.atomic.AtomicBoolean,
    private val gate: CompletableDeferred<Unit>,
) : VoicePlaybackSink by delegate {
    override suspend fun pauseAsHold(onOutcome: ((VoiceActionOutcome) -> Unit)?): VoiceResponse {
        hostPaused.set(true)
        gate.await()
        return VoiceResponse.Earcon(EarconId.SUCCESS)
    }
}
