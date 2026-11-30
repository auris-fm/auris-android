package au.com.shiftyjelly.pocketcasts.voicecontrol.playback

// BARGE-IN TESTS (interruption contract, ruling in core:a787ed4a). Kept in a dedicated file:
// the contract has its own two paths (live-socket interrupt frame, closed-socket pending report)
// and its own failure modes, and CloudRouteSinkTest is already at the limit of one file's
// usefulness. The fixtures mirror TestDeps' shape (same fake transports, same event flows) so
// the two suites stay readable as one body of work.

import au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteEvent
import au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnFrame
import au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTokenProviding
import au.com.shiftyjelly.pocketcasts.repositories.fingerprint.FingerprintTimingManager
import au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransport
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer.Completion
import au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.SpokenTemplateResolver
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.PlaybackContext
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceResponse
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.timeout
import org.mockito.kotlin.whenever

private val playbackContext = PlaybackContext(episodeId = "episode-id", clientPositionMs = 50_000L)
private const val FIRST_WIRE_ID = "6f9619ff-8b86-d011-b42d-00c04fc964ff"
private const val SECOND_WIRE_ID = "6f9619ff-8b86-d011-b42d-00c04fc964fe"

/** A transport fake that records the auth frames it is handed and its interrupt sends. */
private class RecordingTransport(
    private val events: Flow<CloudRouteEvent>,
    private val authFrames: MutableList<CloudTurnFrame.Authenticate>,
    private val interrupts: MutableList<Pair<String, Long?>>,
    private val interruptAccepted: Boolean = false,
) : CloudTurnTransport {
    override fun exchange(frame: CloudTurnFrame): Flow<CloudRouteEvent> = flow {
        authFrames.add(frame as CloudTurnFrame.Authenticate)
        events.collect { emit(it) }
    }

    override fun sendInterrupt(requestId: String, playbackPositionMs: Long?): Boolean {
        interrupts.add(requestId to playbackPositionMs)
        return interruptAccepted
    }
}

internal class CloudRouteSinkBargeInTest {

    /** PATH 1: the turn socket is live — the onset stops the answer AND the frame goes out. */
    @Test
    fun `speech onset while the socket is live stops the answer and sends the interrupt frame`() = runBlocking {
        val player = mock<CloudAudioPlayer>()
        whenever(player.audioWritten).thenReturn(true)
        whenever(player.isPlaying).thenReturn(true)
        whenever(player.playbackPositionMs()).thenReturn(1200L)
        val authFrames = mutableListOf<CloudTurnFrame.Authenticate>()
        val interrupts = mutableListOf<Pair<String, Long?>>()
        // A live stream the case can extend: frames keep arriving after the onset, as they do
        // when the server has not yet processed the interrupt.
        val stream = kotlinx.coroutines.flow.MutableSharedFlow<CloudRouteEvent>(replay = 8, extraBufferCapacity = 8)
        stream.tryEmit(CloudRouteEvent.Connected("pcm_s16le@24k"))
        stream.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(1, 2)))
        val deps = CloudRouteSinkBargeInDeps(
            audioPlayer = player,
            events = stream,
            interruptAccepted = true,
        )
        val sink = deps.sink(authFrames, interrupts)

        val turnJob = launch(Dispatchers.Default) { sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID) }
        // Synchronise on the frame actually processed: audibility is credited in the same
        // mutex block as the submission, so this wait cannot pass before it.
        org.mockito.kotlin.verify(player, timeout(2_000)).play()

        assertTrue("a playing answer must make the onset barge-in", sink.stopForSpeechOnset())
        assertEquals(
            "the interrupt frame rides the LIVE socket, addressed to the playing turn",
            listOf(FIRST_WIRE_ID to 1200L),
            interrupts,
        )
        org.mockito.kotlin.verify(player).stop()
        // Frames still in flight after the interruption must NOT restart what the user silenced.
        stream.tryEmit(CloudRouteEvent.AudioFrame("pcm_s16le@24k", byteArrayOf(3, 4)))
        kotlinx.coroutines.delay(300)
        org.mockito.kotlin.verify(player, times(1)).submitFrame(any())
        turnJob.cancel()
    }

    /** PATH 2: the socket closed after `done` — no frame, but the report rides the next auth. */
    @Test
    fun `speech onset after done reports the interruption on the next turn's auth frame`() = runBlocking {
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

        val first = sink.routeToCloud("question", playbackContext, admitted = FIRST_WIRE_ID)
        assertEquals("the control turn must end normally", VoiceResponse.Silent, first.feedback)
        assertTrue("buffered audio is still playing after done (fixture premise)", sink.stopForSpeechOnset())
        assertEquals(
            "the socket is gone; the fact must NOT travel on its own frame",
            emptyList<Pair<String, Long?>>(),
            interrupts,
        )
        assertEquals(
            "the first turn's own auth frame predates the onset and carries nothing",
            emptyList<CloudTurnFrame.InterruptReport>(),
            authFrames.single().interrupts,
        )

        // A LOCALLY HANDLED request between the onset and the next cloud turn changes nothing:
        // it never reaches the sink, so the report must still be sitting there (nothing to
        // assert — the second turn below IS the proof it survived).

        // A follow-up INSIDE the same conversation (a live grace turn resumes the conversation
        // the answer belongs to; the locally handled request in between never touched the sink).
        val second = sink.routeToCloud("follow-up", playbackContext, admitted = SECOND_WIRE_ID, isLiveGraceTurn = true)
        assertEquals(VoiceResponse.Silent, second.feedback)
        assertEquals(
            "the next cloud turn's auth frame carries the pending report",
            listOf(CloudTurnFrame.InterruptReport(FIRST_WIRE_ID, 750L)),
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
        assertTrue(sink.stopForSpeechOnset())
        // The conversation is abandoned: its admission state is forgotten, so the next turn
        // CREATES a new conversation.
        deps.conversationAdmission.reset()

        sink.routeToCloud("next question", playbackContext, admitted = SECOND_WIRE_ID)
        assertEquals(
            "a report must not haunt a conversation the user has left",
            emptyList<CloudTurnFrame.InterruptReport>(),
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

        assertEquals(false, sink.stopForSpeechOnset())
        assertEquals(emptyList<Pair<String, Long?>>(), interrupts)
        org.mockito.kotlin.verify(player, org.mockito.kotlin.never()).stop()
    }
}

/** Fixture deps mirroring CloudRouteSinkTest's TestDeps, narrowed to what barge-in needs. */
private class CloudRouteSinkBargeInDeps(
    private val audioPlayer: CloudAudioPlayer?,
    private val events: Flow<CloudRouteEvent>,
    private val interruptAccepted: Boolean = false,
) {
    val conversationAdmission = CloudConversationAdmission()

    fun sink(
        authFrames: MutableList<CloudTurnFrame.Authenticate>,
        interrupts: MutableList<Pair<String, Long?>>,
    ): CloudRouteSink {
        val factory: ((String, okhttp3.OkHttpClient, au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransportObserver?) -> au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransport) =
            { _, _, _ -> RecordingTransport(events, authFrames, interrupts, interruptAccepted) }
        return sinkWithFactory(factory)
    }

    private fun sinkWithFactory(
        factory: (String, okhttp3.OkHttpClient, au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransportObserver?) -> au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransport,
    ): CloudRouteSink = CloudRouteSink(
        resolveBaseUrl = { "https://cloud.example.com" },
        tokenProvider = object : CloudTokenProviding {
            override suspend fun currentToken(): String? = "user_test"
        },
        playbackSink = mock<VoicePlaybackSink>(),
        fingerprintTimingManager = mock<FingerprintTimingManager>(),
        playbackContextProvider = object : PlaybackContextProvider {
            override fun current(): PlaybackContext = playbackContext
        },
        conversationAdmission = conversationAdmission,
        cloudPlaybackContextState = CloudPlaybackContextState(),
        analytics = mock<CloudRouteAnalytics>(),
        templateResolver = SpokenTemplateResolver(emptyMap()),
        currentLocale = { java.util.Locale.ENGLISH },
        isHostPlaying = { true },
        elapsedNowMs = { 0L },
        currentPlaybackPositionMs = { 50_000 },
        audioPlayer = audioPlayer,
        transportFactory = factory,
    )
}
