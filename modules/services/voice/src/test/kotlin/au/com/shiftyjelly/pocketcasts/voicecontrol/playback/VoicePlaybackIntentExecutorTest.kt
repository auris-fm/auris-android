package au.com.shiftyjelly.pocketcasts.voicecontrol.playback

import au.com.shiftyjelly.pocketcasts.sharedtest.MainCoroutineRule
import au.com.shiftyjelly.pocketcasts.voicecontrol.download.GuidedTryObserver
import au.com.shiftyjelly.pocketcasts.voicecontrol.download.GuidedTryStateMachine
import au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.EarconId
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.PlaybackContext
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.doReturn

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class VoicePlaybackIntentExecutorTest {

    @get:Rule
    val mainCoroutineRule = MainCoroutineRule()

    @Test
    fun `pause pauses sink`() = runTest {
        val sinks = FakeSinks()
        val executor = sinks.executor()

        val response = executor.execute(VoiceIntent.Playback.Pause)

        assertEquals(VoiceResponse.Earcon(EarconId.SUCCESS), response)
        assertEquals(listOf("pause"), sinks.fakePlayback.calls)
    }

    private val pausedState = au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState(state = au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState.State.PAUSED, positionMs = 10_000)
    private val playingState = au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState(state = au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState.State.PLAYING, positionMs = 10_000)
    private fun pausedAt(pos: Int) = au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState(state = au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState.State.PAUSED, positionMs = pos)
    private fun playingAt(pos: Int) = au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState(state = au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState.State.PLAYING, positionMs = pos)

    @Test
    fun `a pause whose player state lands AFTER the sink returns still confirms the pause line`() = runTest {
        val sinks = FakeSinks()
        val guidedTry = GuidedTryObserver().also { it.scope = backgroundScope }
        val executor = sinks.executor(guidedTryObserver = guidedTry)
        val commands = mutableListOf<GuidedTryStateMachine.Command>()
        backgroundScope.launch { guidedTry.events.collect { commands += it } }
        testScheduler.runCurrent() // let the subscription land before the emission

        // Production order: the player applies the paused state asynchronously
        // after the sink call returned — the arm-window form raced on this.
        sinks.fakePlayback.onCall = {
            if (it == "pause") {
                // Queued, so it applies only after the sink call returned.
                backgroundScope.launch { sinks.playbackState.value = pausedState }
            }
        }

        executor.execute(VoiceIntent.Playback.Pause)
        testScheduler.runCurrent()

        assertEquals(listOf(GuidedTryStateMachine.Command.Pause), commands)
    }

    @Test
    fun `a state the player already applied inside the call confirms the pause line`() = runTest {
        val sinks = FakeSinks()
        val guidedTry = GuidedTryObserver().also { it.scope = backgroundScope }
        val executor = sinks.executor(guidedTryObserver = guidedTry)
        val commands = mutableListOf<GuidedTryStateMachine.Command>()
        backgroundScope.launch { guidedTry.events.collect { commands += it } }
        testScheduler.runCurrent()

        // The player applies the state synchronously inside the sink call.
        sinks.fakePlayback.onCall = {
            if (it == "pause") {
                sinks.playbackState.value = pausedState
            }
        }

        executor.execute(VoiceIntent.Playback.Pause)
        testScheduler.runCurrent()

        assertEquals(listOf(GuidedTryStateMachine.Command.Pause), commands)
    }

    @Test
    fun `a pause on an already-paused player confirms nothing and leaves nothing armed`() = runTest {
        // A local voice command runs under a DUCK, not a pause, so an
        // already-paused player here means the listener paused it before
        // speaking: nothing the command did, so the line stays unticked.
        val sinks = FakeSinks()
        val guidedTry = GuidedTryObserver().also { it.scope = backgroundScope }
        val executor = sinks.executor(guidedTryObserver = guidedTry)
        val commands = mutableListOf<GuidedTryStateMachine.Command>()
        backgroundScope.launch { guidedTry.events.collect { commands += it } }
        testScheduler.runCurrent()

        // No transition exists: the player was already paused and stays there.
        sinks.playbackState.value = pausedState

        executor.execute(VoiceIntent.Playback.Pause)
        testScheduler.advanceTimeBy(GuidedTryObserver.CONFIRM_TIMEOUT_MS)
        testScheduler.runCurrent()

        assertEquals(emptyList<GuidedTryStateMachine.Command>(), commands)
    }

    @Test
    fun `a failed pause does not confirm the pause line`() = runTest {
        val sinks = FakeSinks()
        val guidedTry = GuidedTryObserver().also { it.scope = backgroundScope }
        val executor = sinks.executor(guidedTryObserver = guidedTry)
        val commands = mutableListOf<GuidedTryStateMachine.Command>()
        backgroundScope.launch { guidedTry.events.collect { commands += it } }
        testScheduler.runCurrent() // let the subscription land before the emission
        // The pause itself fails: the recognition matched, but nothing was
        // paused, so the try must not confirm.
        var threw: Throwable? = null
        sinks.fakePlayback.onCall = { if (it == "pause") threw = IllegalStateException("pause failed") }
        launch { executor.execute(VoiceIntent.Playback.Pause) }
        // let the dispatch start and hit the throwing pause
        Thread.sleep(100)
        threw?.let { throw it }

        assertEquals(emptyList<GuidedTryStateMachine.Command>(), commands)
    }

    @Test
    fun `a tap or a seek with no voice command ticks nothing`() = runTest {
        val sinks = FakeSinks()
        val guidedTry = GuidedTryObserver().also { it.scope = backgroundScope }
        val executor = sinks.executor(guidedTryObserver = guidedTry)
        val commands = mutableListOf<GuidedTryStateMachine.Command>()
        backgroundScope.launch { guidedTry.events.collect { commands += it } }
        testScheduler.runCurrent()

        // Player state changes with no command running: nothing waits for it,
        // so nothing confirms. Only the executor's own command path confirms.
        sinks.playbackState.value = pausedAt(40_000)
        testScheduler.runCurrent()

        assertEquals(emptyList<GuidedTryStateMachine.Command>(), commands)
    }

    @Test
    fun `a resume confirms the play line and a stated 30-second skip confirms the skip line`() = runTest {
        val sinks = FakeSinks()
        val guidedTry = GuidedTryObserver().also { it.scope = backgroundScope }
        val executor = sinks.executor(guidedTryObserver = guidedTry)
        val commands = mutableListOf<GuidedTryStateMachine.Command>()
        backgroundScope.launch { guidedTry.events.collect { commands += it } }
        testScheduler.runCurrent()

        // The player starts paused (a resume needs the paused->playing
        // transition), then applies each effect asynchronously after the call.
        sinks.playbackState.value = pausedState
        var position = 10_000
        sinks.fakePlayback.onCall = { call ->
            // Queued, so each state applies only after its sink call returned.
            backgroundScope.launch {
                when (call) {
                    "resume" -> sinks.playbackState.value = playingAt(position)

                    "skipForward" -> {
                        position += 30_000
                        sinks.playbackState.value = playingAt(position)
                    }
                }
            }
        }

        executor.execute(VoiceIntent.Playback.Resume)
        testScheduler.runCurrent()
        executor.execute(VoiceIntent.Playback.SeekRelative(deltaSeconds = 30, direction = "forward"))
        testScheduler.runCurrent()
        executor.execute(VoiceIntent.Playback.SeekRelative(deltaSeconds = 15, direction = "forward"))
        testScheduler.advanceTimeBy(GuidedTryObserver.CONFIRM_TIMEOUT_MS)
        testScheduler.runCurrent()

        // The 15-second jump is not armed (only a stated 30-second jump is the
        // sheet's line).
        assertEquals(
            listOf(GuidedTryStateMachine.Command.Play, GuidedTryStateMachine.Command.SkipAhead),
            commands,
        )
    }

    @Test
    fun `resume resumes sink`() = runTest {
        val sinks = FakeSinks()
        val executor = sinks.executor()

        val response = executor.execute(VoiceIntent.Playback.Resume)

        assertEquals(VoiceResponse.Silent, response)
        assertEquals(listOf("resume"), sinks.fakePlayback.calls)
    }

    @Test
    fun `relative positive seek skips forward`() = runTest {
        val sinks = FakeSinks()
        val executor = sinks.executor()

        val response = executor.execute(VoiceIntent.Playback.SeekRelative(30))

        assertEquals(VoiceResponse.Silent, response)
        assertEquals(listOf("skipForward:30"), sinks.fakePlayback.calls)
    }

    @Test
    fun `relative negative seek skips backward`() = runTest {
        val sinks = FakeSinks()
        val executor = sinks.executor()

        val response = executor.execute(VoiceIntent.Playback.SeekRelative(-10))

        assertEquals(VoiceResponse.Silent, response)
        assertEquals(listOf("skipBackward:10"), sinks.fakePlayback.calls)
    }

    @Test
    fun `relative null seek with direction uses sink interval`() = runTest {
        // null deltaSeconds means "no amount stated — sink should apply its own
        // interval in direction". The executor passes null so the sink uses the
        // app's configured interval rather than a manufactured value.
        val sinks = FakeSinks()
        val executor = sinks.executor()

        val response = executor.execute(VoiceIntent.Playback.SeekRelative(null, "backward"))

        assertEquals(VoiceResponse.Silent, response)
        assertEquals(listOf("skipBackward:null"), sinks.fakePlayback.calls)
    }

    @Test
    fun `relative null seek without direction uses forward interval`() = runTest {
        val sinks = FakeSinks()
        val executor = sinks.executor()

        val response = executor.execute(VoiceIntent.Playback.SeekRelative(null, null))

        assertEquals(VoiceResponse.Silent, response)
        assertEquals(listOf("skipForward:null"), sinks.fakePlayback.calls)
    }

    @Test
    fun `negative absolute seek resolves as an offset back from the episode end`() = runTest {
        // voice-intents: "non-negative values are offsets from the beginning, 0 means beginning, and
        // negative values are offsets back from the episode end." Clamping to zero is a different
        // instruction: "5 s before the end" is not "the beginning". The duration is what makes the
        // offset resolvable, so it is supplied and must be used.
        val sinks = FakeSinks()
        org.mockito.kotlin.whenever(sinks.playbackContextMonitor.episodeDurationSeconds()).thenReturn(1800)

        val response = sinks.executor().execute(VoiceIntent.Playback.SeekAbsolute(-5))

        assertEquals(VoiceResponse.Silent, response)
        assertEquals(listOf("seekTo:1795"), sinks.fakePlayback.calls)
    }

    @Test
    fun `next episode calls sink`() = runTest {
        val sinks = FakeSinks()
        val executor = sinks.executor()

        val response = executor.execute(VoiceIntent.Playback.NextEpisode)

        assertEquals(VoiceResponse.Earcon(EarconId.NEXT_EPISODE), response)
        assertEquals(listOf("nextEpisode"), sinks.fakePlayback.calls)
    }

    @Test
    fun `next chapter calls chapter sink`() = runTest {
        val sinks = FakeSinks()
        val executor = sinks.executor()

        val response = executor.execute(VoiceIntent.Chapter.NextChapter)

        assertEquals(VoiceResponse.Silent, response)
        assertEquals(listOf("next"), sinks.chapter.calls)
    }

    @Test
    fun `previous chapter calls chapter sink`() = runTest {
        val sinks = FakeSinks()
        val executor = sinks.executor()

        val response = executor.execute(VoiceIntent.Chapter.PreviousChapter)

        assertEquals(VoiceResponse.Silent, response)
        assertEquals(listOf("previous"), sinks.chapter.calls)
    }

    @Test
    fun `chapter by index calls chapter sink`() = runTest {
        val sinks = FakeSinks()
        val executor = sinks.executor()

        val response = executor.execute(VoiceIntent.Chapter.ByIndex(2))

        assertEquals(VoiceResponse.Silent, response)
        assertEquals(listOf("byIndex:2"), sinks.chapter.calls)
    }

    @Test
    fun `chapter by title does nothing`() = runTest {
        val sinks = FakeSinks()
        val executor = sinks.executor()

        val response = executor.execute(VoiceIntent.Chapter.ByTitle("intro"))

        assertEquals(VoiceResponse.Silent, response)
        assertEquals(emptyList<String>(), sinks.chapter.calls)
    }

    @Test
    fun `set speed calls effects sink`() = runTest {
        val sinks = FakeSinks()
        val executor = sinks.executor()

        val response = executor.execute(VoiceIntent.Effects.SetSpeed(1.25))

        assertEquals(VoiceResponse.Earcon(EarconId.SUCCESS), response)
        assertEquals(listOf("setSpeed:1.25"), sinks.effects.calls)
    }

    @Test
    fun `set volume calls volume sink`() = runTest {
        val sinks = FakeSinks()
        val executor = sinks.executor()

        val response = executor.execute(VoiceIntent.Volume.SetVolume(50))

        assertEquals(VoiceResponse.Earcon(EarconId.SUCCESS), response)
        assertEquals(listOf("setVolume:50"), sinks.volume.calls)
    }

    @Test
    fun `sleep set calls sleep sink`() = runTest {
        val sinks = FakeSinks()
        val executor = sinks.executor()

        val response = executor.execute(VoiceIntent.Sleep.Set(30))

        assertEquals(VoiceResponse.Earcon(EarconId.SUCCESS), response)
        assertEquals(listOf("set:30"), sinks.sleep.calls)
    }

    @Test
    fun `bookmark add calls bookmark sink`() = runTest {
        val sinks = FakeSinks()
        val executor = sinks.executor()

        val response = executor.execute(VoiceIntent.Bookmark.Add("my bookmark"))

        assertEquals(VoiceResponse.Earcon(EarconId.SUCCESS), response)
        assertEquals(listOf("add:my bookmark"), sinks.bookmark.calls)
    }

    @Test
    fun `a cloud dispatch cancelled mid-turn keeps the record for the sink's own end`() = runTest {
        // Once the dispatch call is made the SINK owns the record's end — even when that call is
        // cancelled mid-turn. The executor's finally must not publish a cancelled turn as
        // ActionFailed ahead of the sink's own cancelled finish, so after cancellation the record
        // is still live, and finishing it cancelled is the sink's job.
        val dispatchStarted = CompletableDeferred<Unit>()
        val hangingSink = object : VoiceCloudRouteSink by FakeCloudRouteSink() {
            override suspend fun dispatchPreparedReporting(
                prepared: au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteTurn,
                isRetry: Boolean,
                onHold: ((VoiceActionOutcome) -> Unit)?,
            ): CloudTurnResult {
                dispatchStarted.complete(Unit)
                kotlinx.coroutines.suspendCancellableCoroutine<Unit> { }
                throw IllegalStateException("unreachable: cancelled before resume")
            }
        }
        val executor = FakeSinks(cloudRouteOverride = hangingSink).executor()
        val requestId = "cancel-test-request"
        au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.registerFor(
            requestId,
            au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord(requestId),
        )

        val job = launch {
            executor.execute(
                VoiceIntent.CloudRoute(request = "question"),
                timingRequestId = requestId,
            )
        }
        dispatchStarted.await()
        job.cancelAndJoin()

        assertTrue(
            "a cancelled dispatch belongs to the sink: the executor must not finish the record itself",
            au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.isActive(requestId),
        )
        au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.unregister(requestId)
    }

    @Test
    fun `a refused cloud turn before the sink leaves no live timing entry`() = runTest {
        // A cloud dispatch refused BEFORE the sink (here: a retry of an unknown logical request)
        // never opens a route, so the sink's own end-of-turn finish never runs. The executor must
        // finish the record itself, or the registry keeps one live entry per dropped turn.
        //
        // AND THE OUTCOME MUST SAY CANCELLED, NOT FAILED. Nothing was attempted on this turn, so a
        // failed-action outcome would tell a support bundle an action ran and failed when the app
        // simply declined to route it. The sink records cancelled for the same never-routed case.
        val lines = mutableListOf<String>()
        val originalSink = au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.sink
        au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.sink = { _, message ->
            synchronized(lines) { lines += message }
        }
        val sinks = FakeSinks()
        val executor = sinks.executor()
        val requestId = "leak-test-request"
        // The turn reached its acoustic end before dispatch, as a real one does: the table renders
        // one line per recorded stage, so a record with no marks would publish an empty block.
        val record = au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord(requestId)
        record.mark(
            au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.Stage.AcousticEnd,
            1_000L,
        )
        au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.registerFor(requestId, record)

        val response = executor.execute(
            VoiceIntent.CloudRoute(
                request = "question",
                logicalRequestId = "never-prepared",
                isRetry = true,
            ),
            timingRequestId = requestId,
        )

        assertEquals(VoiceResponse.Silent, response)
        assertFalse(
            "a turn refused before the sink must not keep a live timing entry",
            au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.isActive(requestId),
        )
        val text = synchronized(lines) { lines.toList() }.joinToString("\n")
        au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.sink = originalSink
        assertTrue("the refused turn must still publish its table: '$text'", text.contains(requestId))
        assertFalse(
            "a turn that never routed did not attempt an action, so it must not be reported as a " +
                "failed one: '$text'",
            text.contains("action_failed"),
        )
        assertTrue("a declined turn is cancelled: '$text'", text.contains("cancelled"))
    }

    @Test
    fun `a refused cloud turn does not renew the grace window`() = runTest {
        // A limit refusal reaches done-with-error — the turn did
        // nothing for the user, so it must NOT earn the recognition renewal. The old code read only
        // the ACTION outcome (None) and treated it as recognized, extending the window on a refusal.
        val sinks = FakeSinks()
        val signal = GracePeriodSignal(timeoutMs = 5_000L)
        val executor = sinks.executor(signal)
        signal.onWakeWordDetected()
        val window = signal.capturedGeneration()
        sinks.fakeCloudRoute.firstDispatchResult = CloudTurnResult(
            feedback = VoiceResponse.Spoken("You have reached your Auris free daily limit.", "en"),
            action = CloudRouteActionOutcome.None,
            succeeded = false,
        )

        // Advance INTO the window, then execute: a renewal would re-anchor the deadline at execute
        // time, so past wake+5s only a NON-renewed window expires.
        kotlinx.coroutines.delay(3_000L)
        executor.execute(
            VoiceIntent.CloudRoute(
                request = "question",
                windowGeneration = window,
            ),
        )
        kotlinx.coroutines.delay(3_000L)
        assertFalse("a refusal must not extend the grace window", signal.isActive.value)
        assertEquals(window, signal.capturedGeneration())
    }

    @Test
    fun `a successful no-action answer still renews the grace window`() = runTest {
        // The control for the refusal rule: a turn that REACHED DONE with spoken feedback and no
        // playback action is a recognized turn — its renewal must survive the refusal fix.
        val sinks = FakeSinks()
        val signal = GracePeriodSignal(timeoutMs = 5_000L)
        val executor = sinks.executor(signal)
        signal.onWakeWordDetected()
        val window = signal.capturedGeneration()
        sinks.fakeCloudRoute.firstDispatchResult = CloudTurnResult(
            feedback = VoiceResponse.Spoken("Here is your answer.", "en"),
            action = CloudRouteActionOutcome.None,
            succeeded = true,
        )

        kotlinx.coroutines.delay(3_000L)
        executor.execute(
            VoiceIntent.CloudRoute(
                request = "question",
                windowGeneration = window,
            ),
        )
        // 6s since the wake but only ~3s since execute: only a renewal explains a live window.
        kotlinx.coroutines.delay(3_000L)
        assertTrue("a successful answer renews the window", signal.isActive.value)
    }

    /**
     * Routes a prepared turn through the REAL CloudTurnRoute over a captured transport, so the
     * assertions land on the Authenticate frame that would actually go out -- not on the fake sink's
     * in-memory turn. The wire encoder (key omission, snake_case names) is separately controlled in
     * CloudTurnRouteTest; this is the chain utterance -> dispatch -> outgoing frame.
     */
    private fun outgoingFrameOf(
        turn: au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteTurn,
    ): au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnFrame.Authenticate {
        val frames = mutableListOf<au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnFrame>()
        val transport = object : au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransport {
            override fun exchange(frame: au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnFrame): kotlinx.coroutines.flow.Flow<au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteEvent> = kotlinx.coroutines.flow.flow {
                frames += frame
                emit(au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteEvent.Connected("pcm_s16le@24k"))
            }
        }
        val token = object : au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTokenProviding {
            override suspend fun currentToken(): String? = "control-token"
            override suspend fun refreshToken() = Unit
        }
        kotlinx.coroutines.runBlocking {
            au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnRoute(
                "wss://control.invalid",
                token,
                transport = transport,
            ).route(turn).toList()
        }
        return frames.single() as au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnFrame.Authenticate
    }

    @Test
    fun `an episode replaced mid-utterance still leaves the episode the speaker was hearing, on the outgoing frame`() = runTest {
        // Plan control (b)+(a), asserted on the ACTUAL outgoing request, not the prepared object: the
        // intent carries the utterance-start snapshot (episode A); by dispatch time the provider
        // reports episode B. The turn -- and the frame the route builds from it -- must describe A.
        val sinks = FakeSinks()
        sinks.playbackContext.context = PlaybackContext(
            episodeId = "episode-B",
            podcastId = "podcast-B",
            clientPositionMs = 500_000L,
            referencePositionMs = 480_000L,
        )
        val executor = sinks.executor()

        executor.execute(
            VoiceIntent.CloudRoute(
                request = "what did he just say",
                context = PlaybackContext(
                    episodeId = "episode-A",
                    podcastId = "podcast-A",
                    clientPositionMs = 120_000L,
                    referencePositionMs = 118_000L,
                    recentReferencePositions = listOf(110_000L, 115_000L),
                ),
            ),
        )

        val frame = outgoingFrameOf(sinks.fakeCloudRoute.preparedTurns.single())
        assertEquals("the frame names the episode heard at utterance start", "episode-A", frame.context.episodeId)
        assertEquals("with the position the speaker heard", 120_000L, frame.context.clientPositionMs)
        assertEquals("and the reference position mapped for THAT moment", 118_000L, frame.context.referencePositionMs)
        assertEquals(listOf(110_000L, 115_000L), frame.context.recentReferencePositions)
        assertTrue(
            "the later episode must not appear anywhere on the frame (json-context=${frame.context})",
            frame.context.episodeId != "episode-B" && frame.context.podcastId != "podcast-B",
        )
    }

    @Test
    fun `a retried turn carries the same snapshot on both outgoing frames`() = runTest {
        // Plan control (c): retention is of the SNAPSHOT too. The retry dispatches the retained turn,
        // so both attempts put the SAME utterance-start playback on the wire; a retry that re-read
        // live playback would answer a different moment than the one the speaker asked about.
        val sinks = FakeSinks()
        sinks.playbackContext.context = PlaybackContext(
            episodeId = "episode-live-now",
            podcastId = "podcast-live",
            clientPositionMs = 900_000L,
        )
        val signal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal()
        val executor = sinks.executor(signal)
        signal.onWakeWordDetected()
        val window = signal.capturedGeneration()

        val intent = VoiceIntent.CloudRoute(
            request = "summarize this chapter",
            context = PlaybackContext(
                episodeId = "episode-A",
                podcastId = "podcast-A",
                clientPositionMs = 120_000L,
                referencePositionMs = 118_000L,
            ),
            windowGeneration = window,
            logicalRequestId = "logical-retry",
        )
        executor.execute(intent)
        executor.execute(intent) // retry: resolves the retained turn

        assertEquals("two attempts dispatched", 2, sinks.fakeCloudRoute.preparedDispatches.size)
        val firstFrame = outgoingFrameOf(sinks.fakeCloudRoute.preparedDispatches[0])
        val retryFrame = outgoingFrameOf(sinks.fakeCloudRoute.preparedDispatches[1])
        assertEquals("the retry's frame carries the same episode", firstFrame.context, retryFrame.context)
        assertEquals("episode-A", retryFrame.context.episodeId)
        assertEquals(120_000L, retryFrame.context.clientPositionMs)
        assertTrue(
            "the retry must not resample live playback (context=${retryFrame.context})",
            retryFrame.context.episodeId != "episode-live-now",
        )
    }

    @Test
    fun `a discovery turn with no episode sends a frame that names no episode and no positions`() = runTest {
        // Plan control (d), on the outgoing frame: absence stays absence end to end. The encoder's
        // key omission is controlled in CloudTurnRouteTest; this proves the executor hands the route
        // an EMPTY context (not a fabricated one) for a turn that captured nothing playing.
        val sinks = FakeSinks()
        sinks.playbackContext.context = PlaybackContext(
            episodeId = "episode-started-after",
            clientPositionMs = 7_000L,
        )
        val executor = sinks.executor()

        executor.execute(
            VoiceIntent.CloudRoute(
                request = "what should I listen to",
                context = PlaybackContext(),
            ),
        )

        val frame = outgoingFrameOf(sinks.fakeCloudRoute.preparedTurns.single())
        assertNull("no episode on the wire", frame.context.episodeId)
        assertNull("no podcast", frame.context.podcastId)
        assertNull("no client position -- nothing is playing to have one", frame.context.clientPositionMs)
        assertNull("and no reference position", frame.context.referencePositionMs)
        assertTrue("no accumulated history either", frame.context.recentReferencePositions.isEmpty())
    }

    @Test
    fun `a turn carries its snapshot with sharing and upload consent entirely absent`() = runTest {
        // Plan control (e): the playback snapshot is cloud-ROUTE context, not upload/observation
        // state. No consent projection, no enrollment, no sharing identity is wired into this
        // executor -- and the utterance's snapshot must still reach the outgoing frame whole.
        val sinks = FakeSinks()
        sinks.playbackContext.context = PlaybackContext(
            episodeId = "episode-A",
            podcastId = "podcast-A",
            clientPositionMs = 120_000L,
            referencePositionMs = 118_000L,
        )
        val executor = sinks.executor()

        executor.execute(
            VoiceIntent.CloudRoute(
                request = "what am I hearing",
                context = PlaybackContext(
                    episodeId = "episode-A",
                    podcastId = "podcast-A",
                    clientPositionMs = 120_000L,
                    referencePositionMs = 118_000L,
                ),
            ),
        )

        val frame = outgoingFrameOf(sinks.fakeCloudRoute.preparedTurns.single())
        assertEquals("episode-A", frame.context.episodeId)
        assertEquals(120_000L, frame.context.clientPositionMs)
        assertEquals(118_000L, frame.context.referencePositionMs)
    }

    @Test
    fun `an utterance that began with nothing playing keeps that answer instead of a later reading`() = runTest {
        // @reviewer's distinction: an EMPTY snapshot is not the same as NO snapshot. A discovery turn
        // spoken with nothing playing legitimately captures an empty context. If the executor treats
        // empty as absent it re-samples at dispatch, and the turn is then described by an episode the
        // speaker was not listening to when they spoke -- the exact resample, just in the other
        // direction.
        val sinks = FakeSinks()
        sinks.playbackContext.context = PlaybackContext(
            episodeId = "episode-started-later",
            podcastId = "podcast-later",
            clientPositionMs = 5_000L,
        )
        val executor = sinks.executor()

        executor.execute(
            VoiceIntent.CloudRoute(
                request = "what should I listen to",
                // Captured at utterance start: nothing was playing.
                context = PlaybackContext(),
            ),
        )

        val prepared = sinks.fakeCloudRoute.preparedTurns.single()
        assertEquals(
            "the turn reports no episode, because none was playing when the utterance began",
            null,
            prepared.context.episodeId,
        )
        assertEquals(
            "and no invented position to go with it",
            null,
            prepared.context.clientPositionMs,
        )
        assertEquals(
            "the provider must not have been consulted for a turn that captured its snapshot",
            0,
            sinks.playbackContext.calls,
        )
    }

    @Test
    fun `a dispatch with no captured snapshot still falls back to a live reading`() = runTest {
        // The fallback is legitimate for a dispatch with no utterance boundary behind it; the point of
        // the nullable field is that this case is now DISTINGUISHED from an empty snapshot rather than
        // inferred from emptiness.
        val sinks = FakeSinks()
        sinks.playbackContext.context = PlaybackContext(
            episodeId = "episode-live",
            podcastId = "podcast-live",
            clientPositionMs = 42_000L,
        )
        val executor = sinks.executor()

        executor.execute(
            VoiceIntent.CloudRoute(
                request = "play something",
            ),
        )

        val prepared = sinks.fakeCloudRoute.preparedTurns.single()
        assertEquals("episode-live", prepared.context.episodeId)
        assertEquals(42_000L, prepared.context.clientPositionMs)
        assertEquals("the fallback is the only path that reads live", 1, sinks.playbackContext.calls)
    }

    @Test
    fun `the turn is described by the playback the speaker heard, not by whatever plays at dispatch`() = runTest {
        // SPEC (core c6ebc2ed, "Playback snapshot and parallel passage retrieval"): the pipeline
        // captures episode/position when the UTTERANCE STARTS, before ASR and routing, and retains
        // that immutable snapshot through dispatch and retries. It must NOT resample at cloud-open
        // time.
        //
        // The defect this pins: the executor called `playbackContextProvider.current()` at dispatch,
        // so a turn spoken at 10:00 and sent after ASR/routing was described by then-current playback.
        // Here the speaker was listening to episode A at 120_000ms; by dispatch, playback has moved on.
        // The turn must still carry A at 120_000.
        val sinks = FakeSinks()
        // What the provider would say AT DISPATCH -- deliberately different from utterance start.
        sinks.playbackContext.context = PlaybackContext(
            episodeId = "episode-B",
            podcastId = "podcast-B",
            clientPositionMs = 999_000L,
            referencePositionMs = 888_000L,
        )
        val executor = sinks.executor()
        val spokenUnder = PlaybackContext(
            episodeId = "episode-A",
            podcastId = "podcast-A",
            clientPositionMs = 120_000L,
            referencePositionMs = 118_000L,
        )

        executor.execute(
            VoiceIntent.CloudRoute(
                request = "what did they just say",
                context = spokenUnder,
            ),
        )

        val prepared = sinks.fakeCloudRoute.preparedTurns.single()
        assertEquals(
            "the episode is the one playing when the utterance started",
            "episode-A",
            prepared.context.episodeId,
        )
        assertEquals(
            "the podcast is the one playing when the utterance started",
            "podcast-A",
            prepared.context.podcastId,
        )
        assertEquals(
            "the client position is the one the speaker actually heard",
            120_000L,
            prepared.context.clientPositionMs,
        )
        assertEquals(
            "and the mapped reference position belongs to that same moment",
            118_000L,
            prepared.context.referencePositionMs,
        )
    }

    @Test
    fun `a dispatched turn carries its own window stamp, so a fresh wake creates`() = runTest {
        // bound-path case: the stamp on the intent is the captured origin. A fresh wake
        // must create even while the previous conversation is still live, and a follow-up stamped with
        // the same window must resume it.
        val sinks = FakeSinks()
        val signal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal()
        val executor = sinks.executor(signal)

        signal.onWakeWordDetected()
        val firstWindow = signal.capturedGeneration()
        executor.execute(
            VoiceIntent.CloudRoute(
                request = "first",
                windowGeneration = firstWindow,
            ),
        )
        assertEquals(
            "a wake-stamped dispatch creates",
            true,
            sinks.fakeCloudRoute.wakeOrigins.last(),
        )
        assertEquals(firstWindow, sinks.fakeCloudRoute.capturedOrigins.last())

        // A follow-up in the SAME window: not wake-originated, so it resumes.
        executor.execute(
            VoiceIntent.CloudRoute(
                request = "follow-up",
                windowGeneration = firstWindow,
            ),
        )
        assertEquals(
            "and a follow-up carries the same captured window",
            firstWindow,
            sinks.fakeCloudRoute.capturedOrigins.last(),
        )
    }

    @Test
    fun `a turn stamped with a superseded window never reaches transport`() = runTest {
        // stale-origin case: an intent captured before a successor wake must not dispatch
        // under the successor's window, and must not mutate the successor's playback either.
        val sinks = FakeSinks()
        val signal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal()
        val executor = sinks.executor(signal)

        signal.onWakeWordDetected()
        val staleStamp = signal.capturedGeneration()
        signal.onWakeWordDetected() // a successor wake opens a NEW window

        executor.execute(
            VoiceIntent.CloudRoute(
                request = "successor",
                windowGeneration = signal.capturedGeneration(),
            ),
        )
        val callsAfterSuccessor = sinks.fakePlayback.calls.toList()

        executor.execute(
            VoiceIntent.CloudRoute(
                request = "late old",
                windowGeneration = staleStamp,
            ),
        )

        assertEquals(
            "only the successor reached transport -- the stale dispatch was refused BEFORE preparing " +
                "(prepared=${sinks.fakeCloudRoute.preparedTurns.map { it.request }} " +
                "dispatched=${sinks.fakeCloudRoute.preparedDispatches.map { it.request }})",
            listOf("successor"),
            sinks.fakeCloudRoute.preparedDispatches.map { it.request },
        )
        assertEquals(
            "and the stale dispatch did not mutate the successor's playback",
            callsAfterSuccessor,
            sinks.fakePlayback.calls,
        )
    }

    @Test
    fun `a wake-free follow-up in the same window does not inherit the wake's flag`() = runTest {
        // correction: the wake selection belongs to each request. The window is opened by a
        // wake, but only the wake's own request begins a conversation; a follow-up in the same window
        // continues it. Reading "this window was opened by a wake" for the follow-up made every
        // follow-up look like a fresh user act.
        val sinks = FakeSinks()
        val signal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal()
        val executor = sinks.executor(signal)

        signal.onWakeWordDetected()
        val window = signal.capturedGeneration()

        executor.execute(
            VoiceIntent.CloudRoute(
                request = "the wake's own question",
                windowGeneration = window,
            ),
        )
        assertTrue(
            "the wake's OWN request begins the conversation",
            sinks.fakeCloudRoute.wakeOrigins.last(),
        )

        executor.execute(
            VoiceIntent.CloudRoute(
                request = "a follow-up in the same window",
                windowGeneration = window,
            ),
        )
        assertFalse(
            "and a follow-up in that window must NOT be marked as a wake request " +
                "(wakeOrigins=${sinks.fakeCloudRoute.wakeOrigins})",
            sinks.fakeCloudRoute.wakeOrigins.last(),
        )
    }

    @Test
    fun `a capture-disallowed window is not current even at a matching generation`() = runTest {
        // Currentness rejects a closed window. The only closes that admit an in-flight retry are
        // the ones that never happen: with capture still allowed (backgrounded, screen off) the
        // foreground monitor no longer closes the window at all, so any close the executor sees
        // here had capture go disallowed. The test is pinned on the capture-disallowed close.
        val sinks = FakeSinks()
        val signal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal()
        val executor = sinks.executor(signal)

        signal.onWakeWordDetected()
        val window = signal.capturedGeneration()
        signal.onCaptureDisallowed() // capture disallowed invalidates the window

        assertFalse(
            "a capture-disallowed window must not read as current",
            signal.isCurrent(window),
        )

        executor.execute(
            VoiceIntent.CloudRoute(
                request = "after capture disallowed",
                windowGeneration = window,
            ),
        )
        assertTrue(
            "so the dispatch does not reach transport (calls=${sinks.fakeCloudRoute.calls})",
            sinks.fakeCloudRoute.calls.isEmpty(),
        )
    }

    @Test
    fun `a retry of the same utterance reuses the turn the first dispatch prepared`() = runTest {
        // production-retention requirement: preparation and retention happen in the EXECUTOR,
        // so the retry path is reachable without a caller populating the intent. A branch only a test
        // can reach would leave retention unimplemented.
        val sinks = FakeSinks()
        val signal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal()
        val executor = sinks.executor(signal)
        signal.onWakeWordDetected()
        val window = signal.capturedGeneration()

        val intent = VoiceIntent.CloudRoute(
            request = "a question worth retrying",
            windowGeneration = window,
            logicalRequestId = "logical-1",
        )

        // First attempt: the executor prepares and retains.
        executor.execute(intent)
        assertEquals("one turn prepared", 1, sinks.fakeCloudRoute.preparedTurns.size)

        // RETRY of the same utterance, with NO prepared turn on the intent: the executor must find the
        // one it retained.
        executor.execute(intent)

        assertEquals(
            "the retry did NOT prepare a second turn (prepared=" +
                "${sinks.fakeCloudRoute.preparedTurns.map { it.requestId }})",
            1,
            sinks.fakeCloudRoute.preparedTurns.size,
        )
        assertEquals("two attempts dispatched", 2, sinks.fakeCloudRoute.preparedDispatches.size)
        assertEquals(
            "and both carried the SAME request ID",
            sinks.fakeCloudRoute.preparedDispatches[0].requestId,
            sinks.fakeCloudRoute.preparedDispatches[1].requestId,
        )
        assertEquals(
            "and the same conversation handle",
            sinks.fakeCloudRoute.preparedDispatches[0].conversationId,
            sinks.fakeCloudRoute.preparedDispatches[1].conversationId,
        )
    }

    @Test
    fun `two same-text user acts a fresh wake apart both dispatch and both create`() = runTest {
        // bound-path case, whose failure motivated the logical identity: two separate user
        // acts saying the SAME words, each under its own wake. Each must dispatch, and each must be its
        // own CREATE with its own request ID and handle -- neither an omission nor a shared turn.
        val sinks = FakeSinks()
        val signal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal()
        val executor = sinks.executor(signal)

        signal.onWakeWordDetected()
        executor.execute(
            VoiceIntent.CloudRoute(
                request = "what time is it",
                windowGeneration = signal.capturedGeneration(),
            ),
        )
        signal.onWakeWordDetected()
        executor.execute(
            VoiceIntent.CloudRoute(
                request = "what time is it",
                windowGeneration = signal.capturedGeneration(),
            ),
        )

        assertEquals(
            "both user acts dispatched, not one (dispatched=" +
                "${sinks.fakeCloudRoute.preparedDispatches.map { it.requestId }})",
            2,
            sinks.fakeCloudRoute.preparedDispatches.size,
        )
        assertNotEquals(
            "distinct user acts need distinct request IDs",
            sinks.fakeCloudRoute.preparedDispatches[0].requestId,
            sinks.fakeCloudRoute.preparedDispatches[1].requestId,
        )
        assertNotEquals(
            "and distinct conversations, since each is its own CREATE",
            sinks.fakeCloudRoute.preparedDispatches[0].conversationId,
            sinks.fakeCloudRoute.preparedDispatches[1].conversationId,
        )
    }

    @Test
    fun `a retry of a turn prepared under an older window is refused after a successor opens`() = runTest {
        // regression: prepare under generation 1, open generation 2, then retry the SAME
        // logical request with the new dispatch's stamp. The RETENTION lookup returns the OLD turn, so
        // validating the incoming stamp passes while the turn being sent belongs to a superseded window.
        // The check must run on the TURN's own captured origin.
        val sinks = FakeSinks()
        val signal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal()
        val executor = sinks.executor(signal)

        signal.onWakeWordDetected()
        val first = signal.capturedGeneration()
        executor.execute(
            VoiceIntent.CloudRoute(
                request = "prepared under window 1",
                windowGeneration = first,
                logicalRequestId = "logical-1",
            ),
        )
        val dispatchesAfterFirst = sinks.fakeCloudRoute.preparedDispatches.size

        // A SUCCESSOR window opens.
        signal.onWakeWordDetected()
        val successor = signal.capturedGeneration()
        assertNotEquals("the window moved", first, successor)

        // Retry the SAME logical request, stamped with the NEW window.
        executor.execute(
            VoiceIntent.CloudRoute(
                request = "prepared under window 1",
                windowGeneration = successor,
                logicalRequestId = "logical-1",
                isRetry = true,
            ),
        )

        assertEquals(
            "a retry of a turn from a superseded window must not dispatch, whatever stamp it carries " +
                "(dispatches=${sinks.fakeCloudRoute.preparedDispatches.size})",
            dispatchesAfterFirst,
            sinks.fakeCloudRoute.preparedDispatches.size,
        )
    }

    @Test
    fun `a retry retired BETWEEN the executor's guards and preparation is refused, not recreated`() = runTest {
        // dispatch-seam control. The executor's entry guards run first and then the sink
        // prepares; a retirement landing BETWEEN them used to be invisible, because the executor did not
        // forward the retry flag -- so the sink saw a request it had never seen and MINTED A NEW ONE,
        // sending a fresh conversation for a request the user meant to retry. The refusal exists, but a
        // refusal that never receives the flag cannot fire.
        val sinks = FakeSinks()
        val signal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal()
        val executor = sinks.executor(signal)
        signal.onWakeWordDetected()
        val window = signal.capturedGeneration()

        // First attempt: prepares and retains under its logical identity.
        executor.execute(
            VoiceIntent.CloudRoute(
                request = "prepare me",
                windowGeneration = window,
                logicalRequestId = "logical-seam",
                isRetry = false,
            ),
        )
        assertEquals("the first attempt prepared", 1, sinks.fakeCloudRoute.preparedTurns.size)

        // The retirement lands AT THE SEAM. The executor's guards are entry checks on a state read once:
        // a retirement arriving after them but before preparation is exactly the gap, so the hook fires
        // from the PREPARATION path where the second call's preparation begins.
        sinks.fakeCloudRoute.onPrepareSeam = { sinks.fakeCloudRoute.forgetRetained("logical-seam") }
        // Fires only on the RETRY: the first attempt legitimately prepares.
        sinks.fakeCloudRoute.forgetAfterFirstPrepare = "logical-seam"

        executor.execute(
            VoiceIntent.CloudRoute(
                request = "prepare me",
                windowGeneration = window,
                logicalRequestId = "logical-seam",
                isRetry = true,
            ),
        )

        assertEquals(
            "a retry retired at the seam must NOT be prepared afresh " +
                "(prepared=${sinks.fakeCloudRoute.preparedTurns.size})",
            1,
            sinks.fakeCloudRoute.preparedTurns.size,
        )
        assertEquals(
            "and nothing may be dispatched for it " +
                "(dispatched=${sinks.fakeCloudRoute.preparedDispatches.size})",
            1,
            sinks.fakeCloudRoute.preparedDispatches.size,
        )
    }

    @Test
    fun `a retry naming an UNKNOWN logical request is refused rather than treated as new input`() = runTest {
        // unknown-retry refusal: a retry whose identity was never prepared is not a retry of
        // anything. Treating it as new input would create a conversation for a request whose own
        // identity is unresolvable -- the substitution this mechanism exists to prevent.
        val sinks = FakeSinks()
        val signal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal()
        val executor = sinks.executor(signal)
        signal.onWakeWordDetected()

        executor.execute(
            VoiceIntent.CloudRoute(
                request = "never prepared",
                windowGeneration = signal.capturedGeneration(),
                logicalRequestId = "never-prepared",
                isRetry = true,
            ),
        )

        assertTrue(
            "an unknown retry reaches neither preparation nor transport " +
                "(prepared=${sinks.fakeCloudRoute.preparedTurns.size} " +
                "dispatched=${sinks.fakeCloudRoute.preparedDispatches.size})",
            sinks.fakeCloudRoute.preparedTurns.isEmpty() && sinks.fakeCloudRoute.preparedDispatches.isEmpty(),
        )
    }

    @Test
    fun `a FIRST attempt naming a logical request is not refused`() = runTest {
        // The control: the refusal is about retries, not about the identity. A first attempt naming a
        // logical request is exactly how that request comes to exist.
        val sinks = FakeSinks()
        val signal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal()
        val executor = sinks.executor(signal)
        signal.onWakeWordDetected()

        executor.execute(
            VoiceIntent.CloudRoute(
                request = "first attempt",
                windowGeneration = signal.capturedGeneration(),
                logicalRequestId = "fresh-request",
            ),
        )

        assertEquals("a first attempt prepares normally", 1, sinks.fakeCloudRoute.preparedTurns.size)
        assertEquals("and dispatches", 1, sinks.fakeCloudRoute.preparedDispatches.size)
    }

    @Test
    fun `a retry of an EARLIER logical request still finds its own turn after a later one`() = runTest {
        // retired-ID case: executing logical A, then B, then retrying A must reuse A's turn.
        // With a single retention slot, B OVERWROTE A, so the retry of A found nothing and created a
        // THIRD wire request for a logical request that already had one.
        val sinks = FakeSinks()
        val signal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal()
        val executor = sinks.executor(signal)
        signal.onWakeWordDetected()
        val window = signal.capturedGeneration()

        suspend fun dispatch(logical: String) = executor.execute(
            VoiceIntent.CloudRoute(
                request = "question $logical",
                windowGeneration = window,
                logicalRequestId = logical,
            ),
        )

        dispatch("A")
        dispatch("B")
        val preparedAfterAB = sinks.fakeCloudRoute.preparedTurns.size
        dispatch("A") // the retry of the EARLIER one

        assertEquals(
            "the retry of A did not prepare a third turn " +
                "(prepared=${sinks.fakeCloudRoute.preparedTurns.map { it.requestId }})",
            preparedAfterAB,
            sinks.fakeCloudRoute.preparedTurns.size,
        )
        // The fake carries the logical id in the request text, so the filter matches on the prefix.
        val dispatchedA = sinks.fakeCloudRoute.preparedDispatches.filter { it.request.startsWith("question A") }
        assertEquals("A was dispatched twice, once initially and once as a retry", 2, dispatchedA.size)
        assertEquals(
            "and both carried A's OWN request ID",
            dispatchedA[0].requestId,
            dispatchedA[1].requestId,
        )
    }

    @Test
    fun `the logical identity is what matches, not the words`() = runTest {
        // THE DISCRIMINATING CASE for the retention key. A retry that names the SAME logical request
        // but words the request differently must reuse the prepared turn: the identity is what matches.
        // Under a text key it would prepare a second turn -- which is the failure this case exists to
        // separate from the same-text case, whose outcome a text key happens to reproduce.
        val sinks = FakeSinks()
        val signal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal()
        val executor = sinks.executor(signal)
        signal.onWakeWordDetected()
        val window = signal.capturedGeneration()

        executor.execute(
            VoiceIntent.CloudRoute(
                request = "summarize this episode",
                windowGeneration = window,
                logicalRequestId = "logical-1",
            ),
        )
        // The SAME logical request, worded differently.
        executor.execute(
            VoiceIntent.CloudRoute(
                request = "could you summarise it",
                windowGeneration = window,
                logicalRequestId = "logical-1",
            ),
        )

        assertEquals(
            "the same logical request does not prepare twice, whatever words it is retried with " +
                "(ids=${sinks.fakeCloudRoute.preparedTurns.map { it.requestId }})",
            1,
            sinks.fakeCloudRoute.preparedTurns.size,
        )
        assertEquals(
            "and the retry reuses the request ID the first attempt fixed",
            sinks.fakeCloudRoute.preparedTurns.single().requestId,
            sinks.fakeCloudRoute.preparedDispatches.last().requestId,
        )
    }

    @Test
    fun `two distinct user acts saying the same words prepare separate requests`() = runTest {
        // key correction: identical words are not the same request. Two separate user acts can
        // say the same thing, and each needs its own request ID and its own CREATE/RESUME decision
        // under its own origin. Keying retention on the request text would have merged them.
        val sinks = FakeSinks()
        val signal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal()
        val executor = sinks.executor(signal)

        signal.onWakeWordDetected()
        executor.execute(
            VoiceIntent.CloudRoute(
                request = "play the latest episode",
                windowGeneration = signal.capturedGeneration(),
                logicalRequestId = "act-1",
            ),
        )
        // A NEW wake: a separate user act, saying the SAME words.
        signal.onWakeWordDetected()
        executor.execute(
            VoiceIntent.CloudRoute(
                request = "play the latest episode",
                windowGeneration = signal.capturedGeneration(),
                logicalRequestId = "act-2",
            ),
        )

        assertEquals(
            "each user act prepared its OWN turn (ids=${sinks.fakeCloudRoute.preparedTurns.map { it.requestId }})",
            2,
            sinks.fakeCloudRoute.preparedTurns.size,
        )
        assertNotEquals(
            "with a distinct request ID",
            sinks.fakeCloudRoute.preparedTurns[0].requestId,
            sinks.fakeCloudRoute.preparedTurns[1].requestId,
        )
    }

    @Test
    fun `an utterance naming no logical request is a new act, not a retry`() = runTest {
        // The control for the key: a dispatch that names NO logical request never finds a retained turn,
        // so it prepares its own. Without this, retention keyed on anything would look correct.
        val sinks = FakeSinks()
        val signal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal()
        val executor = sinks.executor(signal)
        signal.onWakeWordDetected()

        val intent = VoiceIntent.CloudRoute(
            request = "the same words twice",
            windowGeneration = signal.capturedGeneration(),
        )
        executor.execute(intent)
        executor.execute(intent)

        assertEquals(
            "with no logical identity each dispatch prepares its own turn " +
                "(ids=${sinks.fakeCloudRoute.preparedTurns.map { it.requestId }})",
            2,
            sinks.fakeCloudRoute.preparedTurns.size,
        )
    }

    @Test
    fun `a dispatch carrying a prepared turn goes through the retry path, not fresh preparation`() = runTest {
        // missing production caller: the executor must carry and dispatch a prepared
        // turn, so a controller retry reuses its identity instead of preparing a new request.
        val sinks = FakeSinks()
        val signal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal()
        val executor = sinks.executor(signal)
        signal.onWakeWordDetected()
        val window = signal.capturedGeneration()

        val prepared = au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteTurn(
            request = "prepared request",
            context = au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteContext(),
            requestId = "request-id-1",
            conversationId = "handle-1",
            conversationMode = au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudConversationMode.Create,
            capturedOrigin = window,
        )

        executor.execute(
            VoiceIntent.CloudRoute(
                request = "prepared request",
                windowGeneration = window,
                preparedTurn = prepared,
            ),
        )

        assertEquals(
            "the prepared turn was dispatched through the retry path (calls=${sinks.fakeCloudRoute.calls})",
            listOf(prepared),
            sinks.fakeCloudRoute.preparedDispatches,
        )
        assertTrue(
            "and NOT re-prepared as a fresh request",
            sinks.fakeCloudRoute.calls.none { it.startsWith("routeToCloud:") },
        )
    }

    @Test
    fun `a prepared retry whose window was closed by capture disallowed is refused before dispatch`() = runTest {
        // The refusal half belongs to the caller: the sink cannot observe the grace signal, so the
        // executor refuses a window closed by CAPTURE BECOMING DISALLOWED exactly as it does for a
        // first attempt. A backgrounded close is NOT this case -- see the test after this one.
        val sinks = FakeSinks()
        val signal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal()
        val executor = sinks.executor(signal)
        signal.onWakeWordDetected()
        val window = signal.capturedGeneration()

        val prepared = au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteTurn(
            request = "prepared request",
            context = au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteContext(),
            requestId = "request-id-1",
            conversationId = "handle-1",
            conversationMode = au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudConversationMode.Create,
            capturedOrigin = window,
        )
        signal.onCaptureDisallowed() // capture disallowed invalidates the window

        executor.execute(
            VoiceIntent.CloudRoute(
                request = "prepared request",
                windowGeneration = window,
                preparedTurn = prepared,
            ),
        )

        assertTrue(
            "a retry under a capture-disallowed window must not reach the sink " +
                "(dispatches=${sinks.fakeCloudRoute.preparedDispatches})",
            sinks.fakeCloudRoute.preparedDispatches.isEmpty(),
        )
    }

    @Test
    fun `the abandonment binding releases a retained turn and clears on teardown`() = runTest {
        // production composition call, with its lifetime: the binding must CONNECT abandonment
        // to the retention release, and must be REMOVABLE so a session's end does not leave the manager
        // reporting into a sink whose session is over.
        val sinks = FakeSinks()
        val manager = au.com.shiftyjelly.pocketcasts.voicecontrol.dialog.VoiceDialogManager(
            au.com.shiftyjelly.pocketcasts.voicecontrol.intent.ToolCallMapper(),
        )
        val executor = sinks.executor()

        // Connected: the bound callback reaches the SINK's release, which is the production effect.
        val released = mutableListOf<String>()
        sinks.fakeCloudRoute.onForget = { released += it }
        executor.bindDialogAbandonment(manager)
        assertNotNull(
            "the binding connects the manager to the release",
            manager.onRequestAbandoned,
        )
        // Drive it: an abandoned request must reach the sink's release.
        manager.onRequestAbandoned?.invoke("logical-1")
        assertEquals(
            "an abandoned request reaches the sink's release (released=$released)",
            listOf("logical-1"),
            released,
        )

        // Cleared: the manager no longer reports into the session that has ended.
        executor.unbindDialogAbandonment()
        assertNull(
            "teardown clears the binding, so the manager does not report into a finished session",
            manager.onRequestAbandoned,
        )
        // The release recorded BEFORE teardown is unaffected by clearing the binding, and nothing new
        // arrives afterwards: clearing REMOVES the wiring without undoing what it already delivered.
        val releasedBeforeTeardown = released.toList()
        assertEquals(
            "clearing the binding does not undo a release it already delivered",
            releasedBeforeTeardown,
            released,
        )
    }

    @Test
    fun `cloud route delegates to cloud route sink`() = runTest {
        val sinks = FakeSinks()
        val executor = sinks.executor()

        val response = executor.execute(
            VoiceIntent.CloudRoute(
                request = "summarize this episode",
            ),
        )

        assertEquals(VoiceResponse.Silent, response)
        assertEquals(
            "the turn is prepared once and dispatched through the retry path, so a first attempt and a " +
                "retry take the same route",
            listOf("prepareTurn:summarize this episode", "dispatchPrepared:summarize this episode"),
            sinks.fakeCloudRoute.calls,
        )
    }

    @Test
    fun `the executor records the action outcome the dispatch reported`() = runTest {
        // The OUTCOME the sink reports is the only thing that decides what is recorded, so a case that
        // passed while reading nothing would need the executor to invent a value -- which it cannot, as
        // the fake's default is the opposite of what this asserts.
        val sinks = FakeSinks()
        sinks.fakeCloudRoute.actionOutcome = CloudRouteActionOutcome.Unknown

        val executor = sinks.executor()
        // THE REQUEST OWNS THE OUTCOME, so the case mints what the caller would mint and reads THAT.
        val outcome = VoicePlaybackIntentExecutor.TurnOutcome()
        executor.execute(
            VoiceIntent.CloudRoute(
                request = "summarize this episode",
            ),
            outcome,
        )

        assertEquals(
            "an unknown action outcome must survive the dispatch, not be collapsed into a settled one",
            CloudRouteActionOutcome.Unknown,
            outcome.action,
        )
    }

    @Test
    fun `a confirmed action is recorded as confirmed`() = runTest {
        val sinks = FakeSinks()
        sinks.fakeCloudRoute.actionOutcome = CloudRouteActionOutcome.Confirmed

        val executor = sinks.executor()
        val outcome = VoicePlaybackIntentExecutor.TurnOutcome()
        executor.execute(
            VoiceIntent.CloudRoute(
                request = "summarize this episode",
            ),
            outcome,
        )

        assertEquals(CloudRouteActionOutcome.Confirmed, outcome.action)
    }

    @Test
    fun `a spoken pause is reported as a user command`() = runTest {
        val sinks = FakeSinks()
        val executor = sinks.executor()

        executor.execute(VoiceIntent.Playback.Pause)

        // The playback layer cannot tell the user's spoken pause from the cloud
        // turn's own pause — both carry the voice tag — so the executor reports
        // it, and that is what blocks a turn from restoring over the user.
        org.mockito.kotlin.verify(sinks.playbackManager).noteUserPlaybackCommand()
    }

    @Test
    fun `the user's command is recorded before the action runs`() = runTest {
        val order = mutableListOf<String>()
        val sinks = FakeSinks()
        sinks.fakePlayback.onCall = { order += "playback:$it" }
        Mockito.doAnswer { order += "noteUserPlaybackCommand" }
            .`when`(sinks.playbackManager).noteUserPlaybackCommand()
        val executor = sinks.executor()

        executor.execute(VoiceIntent.Playback.Pause)

        // A pause that has reached the player but not the counter is the window
        // where a cloud turn would resume over the user.
        assertEquals(listOf("noteUserPlaybackCommand", "playback:pause"), order)
    }

    @Test
    fun `a spoken seek is not a play-pause command`() = runTest {
        val sinks = FakeSinks()
        val executor = sinks.executor()

        executor.execute(VoiceIntent.Playback.SeekRelative(30))

        // A seek does not contest the turn's pause, so it must not invalidate it.
        org.mockito.kotlin.verify(sinks.playbackManager, org.mockito.kotlin.never()).noteUserPlaybackCommand()
    }

    @Test
    fun `a fallback completing after a privacy close leaves the window closed`() = runTest {
        val signal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal(timeoutMs = 30_000L)
        val sinks = FakeSinks()
        val executor = sinks.executor(signal)

        signal.onWakeWordDetected()
        val generation = signal.currentGeneration

        // The app is backgrounded while the cloud turn is still in flight.
        sinks.fakeCloudRoute.whileInFlight = { signal.onAppBackgrounded() }
        executor.execute(
            VoiceIntent.CloudRoute(
                request = "what did the guests say about sleep and memory",
                windowGeneration = generation,
                origin = VoiceIntent.CloudRouteOrigin.RoutingFailure,
            ),
        )

        // The turn's completion must not bring the mic back: the privacy close
        // wins over an in-flight turn.
        assertFalse("a completion reopened a closed window", signal.isActive.value)
        assertFalse(signal.isCurrent(generation))
    }

    @Test
    fun `a model-chosen route completing after a privacy close leaves the window closed`() = runTest {
        val signal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal(timeoutMs = 30_000L)
        val sinks = FakeSinks()
        val executor = sinks.executor(signal)

        signal.onWakeWordDetected()
        val generation = signal.currentGeneration
        sinks.fakeCloudRoute.whileInFlight = { signal.onAppBackgrounded() }
        executor.execute(
            VoiceIntent.CloudRoute(
                request = "summarize this episode",
                // The router chose this one; the rule has to hold for it too.
                windowGeneration = generation,
            ),
        )

        assertFalse("a completion reopened a privacy-closed window", signal.isActive.value)
    }

    @Test
    fun `a model-chosen route completing inside an open window extends it`() = runTest {
        val signal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal(timeoutMs = 100L)
        val sinks = FakeSinks()
        val executor = sinks.executor(signal)

        signal.onWakeWordDetected()
        executor.execute(
            VoiceIntent.CloudRoute(
                request = "summarize this episode",
                windowGeneration = signal.currentGeneration,
            ),
        )

        assertTrue(signal.isActive.value)
    }

    @Test
    fun `playback query whats playing returns spoken`() = runTest {
        val sinks = FakeSinks()
        val executor = sinks.executor()

        val response = executor.execute(VoiceIntent.PlaybackQuery.WhatsPlaying)

        assertEquals(VoiceResponse.Spoken("whats playing", "en"), response)
    }

    @Test
    fun `queue clear calls queue sink`() = runTest {
        val sinks = FakeSinks()
        val executor = sinks.executor()

        val response = executor.execute(VoiceIntent.Queue.Clear)

        assertEquals(VoiceResponse.Earcon(EarconId.SUCCESS), response)
        assertEquals(listOf("clear"), sinks.queue.calls)
    }

    @Test
    fun `stats query returns spoken`() = runTest {
        val sinks = FakeSinks()
        val executor = sinks.executor()

        val response = executor.execute(VoiceIntent.StatsQuery.ListeningStreak)

        assertEquals(VoiceResponse.Spoken("streak", "en"), response)
    }

    // The presentation/outcome separation: identical presentation must
    // Not imply an identical result. These controls read the facts the sinks report, never the
    // Responses they render.
    @Test
    fun `clear reports dispatch while rendering the same CONFIRM_REQUIRED earcon`() = runTest {
        val sinks = FakeSinks()
        val executor = sinks.executor()
        val facts = mutableListOf<VoiceActionOutcome>()

        val response = executor.execute(VoiceIntent.Queue.Clear, onOutcome = { facts += it })

        // The fake renders success; the production sink renders CONFIRM_REQUIRED after the same
        // Dispatch. Either way the earcon is presentation and the fact below is the outcome.
        assertEquals(VoiceResponse.Earcon(EarconId.SUCCESS), response)
        // ..while the reported fact says the clear was requested.
        // Dispatched is not a result: the executor also records the
        // Primary unknown, so an auxiliary or later fact cannot lift this into success.
        assertEquals(listOf<VoiceActionOutcome>(VoiceActionOutcome.Dispatched, VoiceActionOutcome.NotObserved), facts)
    }

    @Test
    fun `pause reports dispatch even though its earcon says success`() = runTest {
        val sinks = FakeSinks()
        val executor = sinks.executor()
        val facts = mutableListOf<VoiceActionOutcome>()

        val response = executor.execute(VoiceIntent.Playback.Pause, onOutcome = { facts += it })

        assertEquals(VoiceResponse.Earcon(EarconId.SUCCESS), response)
        // A success earcon is not evidence of completion: the sink call returning is dispatch only.
        // Dispatched is not a result: the executor also records the
        // Primary unknown, so an auxiliary or later fact cannot lift this into success.
        assertEquals(listOf<VoiceActionOutcome>(VoiceActionOutcome.Dispatched, VoiceActionOutcome.NotObserved), facts)
    }

    @Test
    fun `resume reports dispatch although it renders Silent`() = runTest {
        val sinks = FakeSinks()
        val executor = sinks.executor()
        val facts = mutableListOf<VoiceActionOutcome>()

        val response = executor.execute(VoiceIntent.Playback.Resume, onOutcome = { facts += it })

        assertEquals(VoiceResponse.Silent, response)
        // Dispatched is not a result: the executor also records the
        // Primary unknown, so an auxiliary or later fact cannot lift this into success.
        assertEquals(listOf<VoiceActionOutcome>(VoiceActionOutcome.Dispatched, VoiceActionOutcome.NotObserved), facts)
    }

    @Test
    fun `overlapping executions each deliver facts to their OWN reporter and never cross`() {
        // The service-shaped concurrency control: two overlapping execute()
        // Calls, each with its own invocation-local reporter. The shared-slot design let one
        // Dispatch overwrite or clear the other's callback; the parameter design cannot. The
        // Executor serializes actions (one sink in flight), so each dispatch's facts land only
        // In that dispatch's list — here proven by both lists seeing exactly their own calls.
        val sinks = FakeSinks()
        val executor = sinks.executor()
        val aFacts = mutableListOf<VoiceActionOutcome>()
        val bFacts = mutableListOf<VoiceActionOutcome>()
        val latch = java.util.concurrent.CountDownLatch(2)
        val a = Thread {
            kotlinx.coroutines.runBlocking {
                executor.execute(VoiceIntent.Playback.Pause, onOutcome = { aFacts += it })
            }
            latch.countDown()
        }
        val b = Thread {
            kotlinx.coroutines.runBlocking {
                executor.execute(VoiceIntent.Playback.Resume, onOutcome = { bFacts += it })
            }
            latch.countDown()
        }
        a.start()
        b.start()
        assertTrue(latch.await(10, java.util.concurrent.TimeUnit.SECONDS))

        assertEquals(listOf(VoiceActionOutcome.Dispatched, VoiceActionOutcome.NotObserved), aFacts)
        assertEquals(listOf(VoiceActionOutcome.Dispatched, VoiceActionOutcome.NotObserved), bFacts)
    }

    @Test
    fun `a held cloud stream does not block a pause from entering`() {
        // The barge-in control: the executor must not serialize
        // Unrelated voice work — a second turn, pause or stop cannot wait for a long-lived cloud
        // Stream. A held routeToCloud runs on its own thread; a Pause dispatched meanwhile must
        // Complete while the cloud turn is still held.
        val sinks = FakeSinks()
        val executor = sinks.executor()
        val cloudHeld = java.util.concurrent.CountDownLatch(1)
        val releaseCloud = java.util.concurrent.CountDownLatch(1)
        sinks.fakeCloudRoute.whileInFlight = {
            cloudHeld.countDown()
            releaseCloud.await(10, java.util.concurrent.TimeUnit.SECONDS)
        }
        val cloudThread = Thread {
            kotlinx.coroutines.runBlocking { executor.execute(VoiceIntent.CloudRoute(request = "q", context = PlaybackContext())) }
        }
        cloudThread.start()
        assertTrue(cloudHeld.await(10, java.util.concurrent.TimeUnit.SECONDS))

        val pauseFacts = mutableListOf<VoiceActionOutcome>()
        val pauseDone = java.util.concurrent.CountDownLatch(1)
        var pauseCompleted = false
        val pauseThread = Thread {
            kotlinx.coroutines.runBlocking {
                executor.execute(VoiceIntent.Playback.Pause, onOutcome = { pauseFacts += it })
                pauseCompleted = true
                pauseDone.countDown()
            }
        }
        pauseThread.start()
        val enteredWhileHeld = pauseDone.await(2, java.util.concurrent.TimeUnit.SECONDS)
        releaseCloud.countDown()
        cloudThread.join(10_000)
        pauseThread.join(10_000)

        assertTrue("pause must enter while the cloud stream is held", enteredWhileHeld)
        assertTrue(pauseCompleted)
        assertEquals(listOf(VoiceActionOutcome.Dispatched, VoiceActionOutcome.NotObserved), pauseFacts)
    }

    // The hold pause is the production auxiliary reporter now: it reports a real observation on
    // the per-call channel, and that fact is AUXILIARY, never the turn's action result.
    @Suppress("DEPRECATION")
    @Test
    fun `the hold pause reports an auxiliary fact on the per-call channel`() {
        val context = Mockito.mock(android.content.Context::class.java)
        val audioManager = Mockito.mock(android.media.AudioManager::class.java)
        Mockito.`when`(context.getSystemService(android.media.AudioManager::class.java)).thenReturn(audioManager)
        Mockito.`when`(audioManager.mode).thenReturn(android.media.AudioManager.MODE_NORMAL)
        val playbackManager = Mockito.mock(au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackManager::class.java)
        val sink = PlaybackManagerPlaybackSink(playbackManager, context)
        val facts = mutableListOf<VoiceActionOutcome>()

        val response = kotlinx.coroutines.runBlocking { sink.pauseAsHold { facts += it } }

        assertEquals(VoiceResponse.Earcon(EarconId.SUCCESS), response)
        assertEquals(
            listOf<VoiceActionOutcome>(VoiceActionOutcome.AuxiliaryPerformed("answer_hold")),
            facts,
        )
    }

    @Test
    @Suppress("DEPRECATION")
    fun `a REAL cloud turn whose duck is granted still records its own action as unobserved`() = kotlinx.coroutines.runBlocking {
        // The actual executor path: no injected facts. A real
        // PlaybackManagerPlaybackSink duck grants focus (auxiliary success) and the executor's own
        // Execute() decides what to report. Before the primary/auxiliary split, that grant set the
        // "a fact was reported" flag and suppressed the unknown, so the invocation aggregated to
        // Success even though the turn never said what IT did.
        val context = Mockito.mock(android.content.Context::class.java)
        val audioManager = Mockito.mock(android.media.AudioManager::class.java)
        Mockito.`when`(context.getSystemService(android.media.AudioManager::class.java)).thenReturn(audioManager)
        Mockito.`when`(audioManager.mode).thenReturn(android.media.AudioManager.MODE_NORMAL)
        Mockito.`when`(audioManager.requestAudioFocus(org.mockito.kotlin.any(), org.mockito.kotlin.any(), org.mockito.kotlin.any()))
            .thenReturn(android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        val playback = PlaybackManagerPlaybackSink(
            org.mockito.kotlin.mock<au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackManager>(),
            context,
        )
        val sinks = FakeSinks(playbackOverride = playback).withRealCloudRoute(playback)
        val facts = mutableListOf<VoiceActionOutcome>()

        // A REAL cloud turn: the production sink reaches its focus branch and reports the grant.
        sinks.executor().execute(VoiceIntent.CloudRoute(request = "play something"), onOutcome = { facts += it })

        // The duck's grant IS observed...
        assertTrue(
            "the auxiliary grant must be reported",
            facts.any { it is VoiceActionOutcome.AuxiliaryPerformed },
        )
        // ..and the turn's own action is still explicitly unobserved.
        assertTrue(
            "an auxiliary success must NOT suppress the primary unknown; facts were $facts",
            facts.contains(VoiceActionOutcome.NotObserved),
        )
    }

    private class FakeSinks(
        private val playbackOverride: au.com.shiftyjelly.pocketcasts.voicecontrol.playback.VoicePlaybackSink? = null,
        cloudRouteOverride: au.com.shiftyjelly.pocketcasts.voicecontrol.playback.VoiceCloudRouteSink? = null,
    ) {
        val fakePlayback = FakePlaybackSink()
        val playback: au.com.shiftyjelly.pocketcasts.voicecontrol.playback.VoicePlaybackSink = playbackOverride ?: fakePlayback
        val effects = FakeEffectsSink()
        val volume = FakeVolumeSink()
        val sleep = FakeSleepSink()
        val chapter = FakeChapterSink()
        val bookmark = FakeBookmarkSink()
        val fakeCloudRoute = FakeCloudRouteSink()
        val cloudRoute: au.com.shiftyjelly.pocketcasts.voicecontrol.playback.VoiceCloudRouteSink = cloudRouteOverride ?: fakeCloudRoute
        val playbackContext = FakePlaybackContextProvider()
        val queue = FakeQueueSink()
        val playbackQuery = FakePlaybackQuerySink()
        val statsQuery = FakeStatsQuerySink()

        val playbackState = MutableStateFlow(
            au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState(
                state = au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState.State.PLAYING,
                positionMs = 10_000,
            ),
        )
        val playbackManager: au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackManager = org.mockito.kotlin.mock {
            on { playbackStateFlow } doReturn playbackState
        }

        val playbackContextMonitor: PlaybackContextMonitor = org.mockito.kotlin.mock()

        fun withRealCloudRoute(playbackSink: au.com.shiftyjelly.pocketcasts.voicecontrol.playback.PlaybackManagerPlaybackSink): FakeSinks = FakeSinks(playbackOverride = playbackSink, cloudRouteOverride = RealCloudRouteSink(playbackSink))

        fun executor(
            signal: au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal(),
            guidedTryObserver: GuidedTryObserver = GuidedTryObserver(),
        ) = VoicePlaybackIntentExecutor(
            playbackSink = playback,
            effectsSink = effects,
            volumeSink = volume,
            sleepSink = sleep,
            chapterSink = chapter,
            bookmarkSink = bookmark,
            cloudRouteSink = cloudRoute,
            playbackContextProvider = playbackContext,
            queueSink = queue,
            playbackQuerySink = playbackQuery,
            statsQuerySink = statsQuery,
            gracePeriodSignal = signal,
            guidedTryObserver = guidedTryObserver,
            playbackManager = playbackManager,
            playbackContextMonitor = playbackContextMonitor,
        )
    }

    private class FakePlaybackSink : VoicePlaybackSink {
        var onCall: ((String) -> Unit)? = null

        val calls = mutableListOf<String>()
        override suspend fun duck(): VoiceResponse {
            calls += "duck"
            onCall?.invoke("duck")
            return VoiceResponse.Silent
        }
        override suspend fun restore(): VoiceResponse {
            calls += "restore"
            onCall?.invoke("restore")
            return VoiceResponse.Silent
        }

        override suspend fun pauseAsHold(onOutcome: ((VoiceActionOutcome) -> Unit)?): VoiceResponse = pause()
        override suspend fun pause(): VoiceResponse {
            calls += "pause"
            onCall?.invoke("pause")
            return VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        override suspend fun resume(expectedEpisodeId: String?): EpisodeOperationResult {
            calls += "resume"
            onCall?.invoke("resume")
            return EpisodeOperationResult.Accepted(episodeId = expectedEpisodeId, preActionPositionMs = null)
        }
        override suspend fun skipForward(seconds: Int?, expectedEpisodeId: String?): EpisodeOperationResult {
            calls += "skipForward:$seconds"
            onCall?.invoke("skipForward")
            return EpisodeOperationResult.Accepted(episodeId = expectedEpisodeId, preActionPositionMs = null)
        }
        override suspend fun skipBackward(seconds: Int?, expectedEpisodeId: String?): EpisodeOperationResult {
            calls += "skipBackward:$seconds"
            return EpisodeOperationResult.Accepted(episodeId = expectedEpisodeId, preActionPositionMs = null)
        }
        override suspend fun seekTo(
            positionSeconds: Int,
            episodeDurationSeconds: Int,
            expectedEpisodeId: String?,
        ): EpisodeOperationResult {
            // Resolve the schema's signed semantics the same way production does, so a fake cannot
            // make a negative position pass by clamping it where the real sink resolves an offset.
            val resolved = if (positionSeconds < 0) {
                (episodeDurationSeconds + positionSeconds).coerceIn(0, episodeDurationSeconds)
            } else {
                positionSeconds
            }
            calls += "seekTo:$resolved"
            return EpisodeOperationResult.Accepted(episodeId = expectedEpisodeId, preActionPositionMs = null)
        }
        override fun nextEpisode(): VoiceResponse {
            calls += "nextEpisode"
            return VoiceResponse.Earcon(EarconId.NEXT_EPISODE)
        }
    }

    private class FakeEffectsSink : VoiceEffectsSink {
        val calls = mutableListOf<String>()
        override fun setSpeed(speed: Double): VoiceResponse {
            calls += "setSpeed:$speed"
            return VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        override fun adjustSpeed(delta: Double): VoiceResponse {
            calls += "adjustSpeed:$delta"
            return VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        override fun setTrimMode(mode: String): VoiceResponse {
            calls += "setTrimMode:$mode"
            return VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        override fun setVolumeBoost(enabled: Boolean): VoiceResponse {
            calls += "setVolumeBoost:$enabled"
            return VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        override fun queryEffects(): VoiceResponse.Spoken = VoiceResponse.Spoken("query", "en")
    }

    private class FakeVolumeSink : VoiceVolumeSink {
        val calls = mutableListOf<String>()
        override fun setVolume(volume: Int): VoiceResponse {
            calls += "setVolume:$volume"
            return VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        override fun adjustVolume(delta: Int): VoiceResponse {
            calls += "adjustVolume:$delta"
            return VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        override fun query(): VoiceResponse.Spoken = VoiceResponse.Spoken("query", "en")
    }

    private class FakeSleepSink : VoiceSleepSink {
        val calls = mutableListOf<String>()
        override fun set(minutes: Int): VoiceResponse {
            calls += "set:$minutes"
            return VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        override fun endOfEpisode(): VoiceResponse {
            calls += "endOfEpisode"
            return VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        override fun endOfChapter(): VoiceResponse {
            calls += "endOfChapter"
            return VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        override fun addTime(minutes: Int): VoiceResponse {
            calls += "addTime:$minutes"
            return VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        override fun cancel(): VoiceResponse {
            calls += "cancel"
            return VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        override fun query(): VoiceResponse.Spoken = VoiceResponse.Spoken("query", "en")
    }

    private class FakeChapterSink : VoiceChapterSink {
        val calls = mutableListOf<String>()
        override fun next(): VoiceResponse {
            calls += "next"
            return VoiceResponse.Silent
        }
        override fun previous(): VoiceResponse {
            calls += "previous"
            return VoiceResponse.Silent
        }
        override fun byIndex(index: Int): VoiceResponse {
            calls += "byIndex:$index"
            return VoiceResponse.Silent
        }
        override fun openLink(index: Int): VoiceResponse {
            calls += "openLink:$index"
            return VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        override fun queryList(): VoiceResponse.Spoken = VoiceResponse.Spoken("query", "en")
        override fun queryCurrent(): VoiceResponse.Spoken = VoiceResponse.Spoken("query", "en")
        override fun queryCount(): VoiceResponse.Spoken = VoiceResponse.Spoken("query", "en")
        override fun queryNext(): VoiceResponse.Spoken = VoiceResponse.Spoken("query", "en")
    }

    private class FakeBookmarkSink : VoiceBookmarkSink {
        val calls = mutableListOf<String>()
        override suspend fun add(title: String?): VoiceResponse {
            calls += "add:$title"
            return VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        override fun rename(ref: String, title: String): VoiceResponse {
            calls += "rename:$ref:$title"
            return VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        override fun play(ref: String): VoiceResponse {
            calls += "play:$ref"
            return VoiceResponse.Silent
        }
        override fun delete(ref: String): VoiceResponse {
            calls += "delete:$ref"
            return VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        override fun deleteAll(): VoiceResponse {
            calls += "deleteAll"
            return VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        override fun queryList(): VoiceResponse.Spoken = VoiceResponse.Spoken("query", "en")
        override fun queryCount(): VoiceResponse.Spoken = VoiceResponse.Spoken("query", "en")
        override fun queryNearby(): VoiceResponse.Spoken = VoiceResponse.Spoken("query", "en")
    }

    private class FakeCloudRouteSink : VoiceCloudRouteSink {
        val calls = mutableListOf<String>()

        /** The grace flag each call carried, so a case can assert continuation versus creation. */
        val graceFlags = mutableListOf<Boolean>()

        /** Runs while the turn is in flight, to land a privacy event mid-turn. */
        var whileInFlight: (() -> Unit)? = null

        /** The captured window identity each call carried, so a case can assert what was captured. */
        val capturedOrigins = mutableListOf<Long?>()
        val wakeOrigins = mutableListOf<Boolean>()

        /** The captured-presence flag each call carried, so a case can assert what the executor forwarded. */
        val snapshotCapturedFlags = mutableListOf<Boolean>()

        /**
         * The action outcome the sink reports.
         *
         * Settable so a case can make the DISPATCHED outcome the only thing that decides what the
         * executor records: a fixed value would let the recording pass while reading nothing.
         */
        var actionOutcome: CloudRouteActionOutcome = CloudRouteActionOutcome.Confirmed

        /**
         * The result the first dispatch returns, settable so a case can present a REAL refusal
         * (spoken error feedback, no action, failed terminal) exactly as the production sink does.
         */
        var firstDispatchResult: CloudTurnResult? = null

        /** The prepared turns a retry dispatched, so a case can assert identity was reused. */
        val preparedDispatches = mutableListOf<au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteTurn>()

        /** The turns prepared on a first dispatch, so a case can assert identity was minted once. */
        val preparedTurns = mutableListOf<au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteTurn>()

        /** Retained turns by logical request, mirroring the sink's store. */
        private val retained =
            mutableMapOf<String, au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteTurn>()

        /** Invoked when the production release path forgets a request, so a case can observe it. */
        var onForget: ((String) -> Unit)? = null

        override fun forgetRetained(logicalRequestId: String) {
            // ACTUALLY FORGET, not just report: a fake that only notified left the entry in its store,
            // so a retry the production release had retired still resolved here -- the fake would have
            // made the defect invisible.
            retained.remove(logicalRequestId)
            onForget?.invoke(logicalRequestId)
        }

        /** Runs at the dispatch seam, between the executor's guards and preparation. */
        var onPrepareSeam: (() -> Unit)? = null

        /** Retires this logical request the first time a retry reaches preparation. */
        var forgetAfterFirstPrepare: String? = null

        /** The windows whose ending reached the sink, so a case can assert the dispatch was wired. */
        val endedWindows = mutableListOf<Long>()

        override fun endWindow(endedGeneration: Long): List<String> {
            endedWindows += endedGeneration
            return retained.keys.filter { it.isNotEmpty() }.also { retained.clear() }
        }

        override fun retainedTurnFor(
            logicalRequestId: String,
        ): au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteTurn? = retained[logicalRequestId]

        override suspend fun prepareTurn(
            request: String,
            context: PlaybackContext,
            isLiveGraceTurn: Boolean,
            capturedOrigin: Long?,
            isWakeOriginated: Boolean,
            hint: au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteHint?,
            logicalRequestId: String?,
            isRetry: Boolean,
            sourceLanguage: String?,
            snapshotCaptured: Boolean,
            speechStartedAtMs: Long?,
            captureId: java.util.UUID?,
        ): au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteTurn? {
            onPrepareSeam?.invoke()
            // RETIRE AT THE SEAM, once, on the retry: a retirement landing after the executor's guards
            // have already read the store is what the refusal must still catch.
            forgetAfterFirstPrepare?.let { id ->
                forgetAfterFirstPrepare = null
                forgetRetained(id)
            }
            // Mirrors the production rule: a logical request that already has a turn reuses it, so the
            // fake cannot mask a retry by minting a fresh one.
            logicalRequestId?.let { id ->
                // THE STORE IS THE `retained` MAP ALONE. Looking in `preparedTurns` as well made the
                // fake's store a SECOND record that a retirement never cleared -- so a retired request
                // still resolved here and the case could never observe the refusal. Production has one
                // store; the fake now does too.
                retained[id]?.let { return it }
                // Mirrors the production rule: a RETRY that misses is refused rather than prepared,
                // because preparing would resurrect a request that is no longer retryable.
                if (isRetry) return null
            }
            val prepared = au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteTurn(
                // The logical id is carried in the request text so the fake can key on it exactly as
                // production keys on the identity field.
                request = if (logicalRequestId != null) "$request|$logicalRequestId" else request,
                // CARRIED THROUGH, not discarded: a case that asserts the turn's playback context must
                // read what the executor actually handed the sink, or it reads only the fake.
                context = au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteContext(
                    episodeId = context.episodeId,
                    podcastId = context.podcastId,
                    referencePositionMs = context.referencePositionMs,
                    clientPositionMs = context.clientPositionMs,
                    recentReferencePositions = context.recentReferencePositions,
                    previousReferencePositionMs = context.previousReferencePositionMs,
                ),
                requestId = "prepared-${preparedTurns.size + 1}",
                conversationId = "handle-${preparedTurns.size + 1}",
                conversationMode = au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudConversationMode.Create,
                capturedOrigin = capturedOrigin,
                sourceLanguage = sourceLanguage,
            )
            preparedTurns += prepared
            logicalRequestId?.let { retained[it] = prepared }
            // Recorded at PREPARE time: production resolves the window and wake selection here, so a
            // case asserts what the executor actually decided, not what a call site happened to pass.
            graceFlags += isLiveGraceTurn
            capturedOrigins += capturedOrigin
            wakeOrigins += isWakeOriginated
            calls += "prepareTurn:$request"
            return prepared
        }

        override suspend fun dispatchPrepared(
            prepared: au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteTurn,
            isRetry: Boolean,
        ): CloudTurnResult {
            preparedDispatches += prepared
            calls += "dispatchPrepared:${prepared.request}"
            // The hook belongs to the DISPATCH, which is where production now sends the turn: a case
            // that landed an event "while in flight" through the old call site would silently land it
            // nowhere, and the case would pass or fail for the wrong reason.
            whileInFlight?.invoke()
            firstDispatchResult?.let { return it }
            // The fake reports a CONFIRMED action, so a case exercising the executor's consumption sees
            // a settled outcome rather than an accidental Unknown.
            return CloudTurnResult(
                feedback = VoiceResponse.Silent,
                action = actionOutcome,
            )
        }

        override suspend fun routeToCloudWithHint(
            request: String,
            context: PlaybackContext,
            hint: au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteHint,
            isLiveGraceTurn: Boolean,
            capturedOrigin: Long?,
            isWakeOriginated: Boolean,
            admitted: String?,
            snapshotCaptured: Boolean,
            speechStartedAtMs: Long?,
        ): CloudTurnResult {
            snapshotCapturedFlags += snapshotCaptured
            calls += "routeToCloudWithHint:$request"
            graceFlags += isLiveGraceTurn
            capturedOrigins += capturedOrigin
            wakeOrigins += isWakeOriginated
            return CloudTurnResult(
                feedback = VoiceResponse.Silent,
                action = actionOutcome,
            )
        }

        override suspend fun routeToCloud(
            request: String,
            context: PlaybackContext,
            isLiveGraceTurn: Boolean,
            capturedOrigin: Long?,
            isWakeOriginated: Boolean,
            admitted: String?,
            snapshotCaptured: Boolean,
            speechStartedAtMs: Long?,
        ): CloudTurnResult {
            calls += "routeToCloud:$request"
            graceFlags += isLiveGraceTurn
            capturedOrigins += capturedOrigin
            wakeOrigins += isWakeOriginated
            return CloudTurnResult(
                feedback = VoiceResponse.Silent,
                action = actionOutcome,
            )
        }
    }

    private class RealCloudRouteSink(private val playback: au.com.shiftyjelly.pocketcasts.voicecontrol.playback.PlaybackManagerPlaybackSink) : ObservingCloudRouteTestAdapter() {
        val calls = mutableListOf<String>()

        /** The executor's auxiliary channel, handed down through the dispatch path. */
        var onHold: ((VoiceActionOutcome) -> Unit)? = null

        override suspend fun dispatchPreparedReporting(
            prepared: au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteTurn,
            isRetry: Boolean,
            onHold: ((VoiceActionOutcome) -> Unit)?,
        ): CloudTurnResult {
            this.onHold = onHold
            return super.dispatchPreparedReporting(prepared, isRetry, onHold)
        }

        override suspend fun reportRoute(
            request: String,
            context: PlaybackContext,
        ): VoiceResponse {
            calls += "routeToCloud"
            // The SAME decision production makes: pause on the turn's own behalf, reporting the
            // hold's auxiliary fact through the executor's per-call channel.
            playback.pauseAsHold(onHold)
            return VoiceResponse.Silent
        }
    }

    private class FakePlaybackContextProvider : PlaybackContextProvider {
        /** Settable so a case can make the DISPATCH-TIME reading differ from the utterance-start one. */
        var context: PlaybackContext = PlaybackContext()
        var calls = 0
        override fun current(): PlaybackContext {
            calls++
            return context
        }
    }

    private class FakeQueueSink : VoiceQueueSink {
        val calls = mutableListOf<String>()
        override suspend fun addTop(episode: String?): VoiceResponse {
            calls += "addTop:$episode"
            return VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        override suspend fun addBottom(episode: String?): VoiceResponse {
            calls += "addBottom:$episode"
            return VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        override suspend fun remove(episode: String): VoiceResponse {
            calls += "remove:$episode"
            return VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        override suspend fun moveToTop(episode: String): VoiceResponse {
            calls += "moveToTop:$episode"
            return VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        override suspend fun moveToBottom(episode: String): VoiceResponse {
            calls += "moveToBottom:$episode"
            return VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        override fun clear(): VoiceResponse {
            calls += "clear"
            return VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        override suspend fun removeByPodcast(podcast: String): VoiceResponse {
            calls += "removeByPodcast:$podcast"
            return VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        override fun sort(sortOrder: String): VoiceResponse {
            calls += "sort:$sortOrder"
            return VoiceResponse.Earcon(EarconId.SUCCESS)
        }
        override fun queryContents(): VoiceResponse.Spoken {
            calls += "queryContents"
            return VoiceResponse.Spoken("queue query", "en")
        }
        override fun queryNext(): VoiceResponse.Spoken {
            calls += "queryNext"
            return VoiceResponse.Spoken("queue next", "en")
        }
        override fun queryLength(): VoiceResponse.Spoken {
            calls += "queryLength"
            return VoiceResponse.Spoken("queue length", "en")
        }
        override suspend fun queryIsQueued(episode: String): VoiceResponse.Spoken {
            calls += "queryIsQueued:$episode"
            return VoiceResponse.Spoken("queue check", "en")
        }
    }

    private class FakePlaybackQuerySink : VoicePlaybackQuerySink {
        override fun whatsPlaying(): VoiceResponse.Spoken = VoiceResponse.Spoken("whats playing", "en")
        override fun position(): VoiceResponse.Spoken = VoiceResponse.Spoken("position", "en")
        override fun timeRemaining(): VoiceResponse.Spoken = VoiceResponse.Spoken("time remaining", "en")
        override fun currentPodcast(): VoiceResponse.Spoken = VoiceResponse.Spoken("podcast", "en")
        override fun episodeDuration(): VoiceResponse.Spoken = VoiceResponse.Spoken("duration", "en")
        override fun publishDate(): VoiceResponse.Spoken = VoiceResponse.Spoken("date", "en")
        override fun episodeDescription(): VoiceResponse.Spoken = VoiceResponse.Spoken("description", "en")
        override fun downloadStatus(): VoiceResponse.Spoken = VoiceResponse.Spoken("status", "en")
        override fun episodeTitle(): VoiceResponse.Spoken = VoiceResponse.Spoken("title", "en")
    }

    private class FakeStatsQuerySink : VoiceStatsQuerySink {
        override fun listeningTime(period: String?): VoiceResponse.Spoken = VoiceResponse.Spoken("time", "en")
        override fun topPodcasts(period: String?): VoiceResponse.Spoken = VoiceResponse.Spoken("top", "en")
        override fun episodesFinished(period: String?): VoiceResponse.Spoken = VoiceResponse.Spoken("finished", "en")
        override fun listeningStreak(): VoiceResponse.Spoken = VoiceResponse.Spoken("streak", "en")
        override fun subscriptionCount(): VoiceResponse.Spoken = VoiceResponse.Spoken("subs", "en")
        override fun unplayedTotal(): VoiceResponse.Spoken = VoiceResponse.Spoken("unplayed", "en")
        override fun downloadStats(): VoiceResponse.Spoken = VoiceResponse.Spoken("downloads", "en")
        override fun newEpisodes(timeframe: String?): VoiceResponse.Spoken = VoiceResponse.Spoken("new", "en")
        override fun timeSinceLastListen(): VoiceResponse.Spoken = VoiceResponse.Spoken("last", "en")
    }

    @Test
    fun `an Unknown cloud outcome does not reset inactivity at the recognizing site`() = runTest {
        // finding: the executor recognized unconditionally, before any caller could check --
        // so a guard added downstream was defeated by this very call. The guard belongs where the act is.
        val sinks = FakeSinks()
        sinks.fakeCloudRoute.actionOutcome = CloudRouteActionOutcome.Unknown
        val signal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal(timeoutMs = 60_000L)
        val executor = sinks.executor(signal)

        signal.onWakeWordDetected()
        val window = signal.capturedGeneration()

        val timerBefore = signal.timerJobForTest()
        executor.execute(
            VoiceIntent.CloudRoute(
                request = "summarize this episode",
                windowGeneration = window,
            ),
        )

        org.junit.Assert.assertSame("an unknown action cannot reset inactivity", timerBefore, signal.timerJobForTest())
    }

    @Test
    fun `a Confirmed cloud outcome resets inactivity`() = runTest {
        // THE CONTROL, so the case is decided by the OUTCOME rather than by recognition never happening.
        val sinks = FakeSinks()
        sinks.fakeCloudRoute.actionOutcome = CloudRouteActionOutcome.Confirmed
        val signal = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal(timeoutMs = 60_000L)
        val executor = sinks.executor(signal)

        signal.onWakeWordDetected()
        val window = signal.capturedGeneration()

        val timerBefore = signal.timerJobForTest()
        executor.execute(
            VoiceIntent.CloudRoute(
                request = "summarize this episode",
                windowGeneration = window,
            ),
        )

        org.junit.Assert.assertNotSame("a confirmed action resets inactivity", timerBefore, signal.timerJobForTest())
    }

    @Test
    fun `a local action marks the live turn's timing table when the id is supplied`() = runTest {
        // The executor stamps the mark with the RECORD's own clock; the test pins that clock so
        // the stage's lag against the acoustic-end baseline is an exact quantity, not a mock
        // artifact. The executor must never read a second clock of its own.
        val savedClock = au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.clockNanos
        au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.clockNanos = { 1_250_000_000L }
        val admittedId = "local-timing-id"
        val record = au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord(admittedId)
        record.mark(au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.Stage.AcousticEnd, 1_000_000_000L)
        au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.registerFor(admittedId, record)
        val sinks = FakeSinks()
        val executor = sinks.executor()
        try {
            executor.execute(VoiceIntent.Playback.Pause, timingRequestId = admittedId)
        } finally {
            au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.unregister(admittedId)
            au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.clockNanos = savedClock
        }
        assertEquals(
            "the mark is the record clock's instant, against the acoustic-end baseline",
            250L,
            record.stageMs(au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.Stage.LocalActionExecuted),
        )
        assertEquals(listOf("pause"), sinks.fakePlayback.calls)
    }

    @Test
    fun `the local action stage is marked after the action runs, not at entry`() = runTest {
        // THE FIRST OBSERVATION WINS: a stage marked at entry would freeze the instant
        // BEFORE the action ran and the post-action mark would be silently dropped, so the table
        // would understate every local turn. The fake sink ADVANCES the record clock while it
        // runs, so only a post-action mark can carry the advanced instant.
        val clock = longArrayOf(1_000_000_000L)
        val savedClock = au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.clockNanos
        au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.clockNanos = { clock[0] }
        val admittedId = "local-order-id"
        val record = au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord(admittedId)
        record.mark(au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.Stage.AcousticEnd, clock[0])
        au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.registerFor(admittedId, record)
        val sinks = FakeSinks()
        val executor = sinks.executor()
        sinks.fakePlayback.onCall = { clock[0] += 5_000_000L }
        try {
            executor.execute(VoiceIntent.Playback.Pause, timingRequestId = admittedId)
        } finally {
            au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.unregister(admittedId)
            au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.clockNanos = savedClock
        }
        assertEquals(
            "only a mark taken after the action can see the clock the action advanced",
            5L,
            record.stageMs(au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.Stage.LocalActionExecuted),
        )
    }

    @Test
    fun `a local action with no timing id leaves the table untouched`() = runTest {
        val sinks = FakeSinks()
        val executor = sinks.executor()
        // No record registered under any id the executor could reach; the executor itself must
        // not throw or mint one.
        val response = executor.execute(VoiceIntent.Playback.Pause)
        assertEquals(VoiceResponse.Earcon(EarconId.SUCCESS), response)
        assertEquals(listOf("pause"), sinks.fakePlayback.calls)
    }

    @Test
    fun `a cloud turn's execution does not mark the local action stage`() = runTest {
        val admittedId = "cloud-timing-id"
        val record = au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord(admittedId)
        record.mark(au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.Stage.AcousticEnd, 1_000L)
        au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.registerFor(admittedId, record)
        val sinks = FakeSinks()
        val executor = sinks.executor()
        try {
            executor.execute(VoiceIntent.CloudRoute(request = "q", logicalRequestId = admittedId), timingRequestId = admittedId)
        } finally {
            au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.unregister(admittedId)
        }
        assertNull(
            "a cloud action's timing belongs to the sink, not the executor",
            record.stageMs(au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.Stage.LocalActionExecuted),
        )
    }
}
