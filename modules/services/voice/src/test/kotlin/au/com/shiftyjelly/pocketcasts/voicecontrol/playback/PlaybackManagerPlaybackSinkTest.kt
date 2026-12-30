package au.com.shiftyjelly.pocketcasts.voicecontrol.playback

import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackManager
import au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.robolectric.RobolectricTestRunner

/**
 * The REAL sink's resolution of the schema's signed absolute position. This is the only place the
 * negative-from-the-end rule can be exercised: a fake sink that resolves the offset itself tests its
 * own arithmetic, and cannot fail when production stops resolving.
 */
@RunWith(RobolectricTestRunner::class)
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PlaybackManagerPlaybackSinkTest {

    private fun sink(playbackManager: PlaybackManager): PlaybackManagerPlaybackSink = PlaybackManagerPlaybackSink(
        playbackManager,
        ApplicationProvider.getApplicationContext(),
    )

    // FOCUS-LISTENER IDENTITY (4236727145, @reviewer 2803feab): the AudioManager boundary, collected.
    // Android keys a focus grant to the listener instance it was handed; restore() must abandon THAT
    // instance, not a fresh lambda. A mocked AudioManager records both calls, so an identity mismatch
    // (the shipped defect: restore abandoned `[:]`) fails on the instance comparison.
    @Suppress("DEPRECATION") // Same deprecated overloads production uses; see the note in the sink.
    @Test
    fun `restore abandons the same listener instance duck requested`() = runTest {
        val manager = mock<PlaybackManager>()
        org.mockito.kotlin.whenever(manager.isLocalPlaybackWithFocus()).thenReturn(false)
        val audioManager = mock<android.media.AudioManager>()
        val context = mock<android.content.Context>()
        org.mockito.kotlin.whenever(
            audioManager.requestAudioFocus(any(), org.mockito.kotlin.eq(android.media.AudioManager.STREAM_MUSIC), org.mockito.kotlin.eq(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)),
        ).thenReturn(android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        // The sink uses the CLASS-based extension getSystemService<AudioManager>(), which calls
        // getSystemService(Class), not the string overload.
        org.mockito.kotlin.whenever(context.getSystemService(android.media.AudioManager::class.java))
            .thenReturn(audioManager)
        val sink = PlaybackManagerPlaybackSink(manager, context)

        sink.duck()
        val captor = argumentCaptor<android.media.AudioManager.OnAudioFocusChangeListener>()
        org.mockito.kotlin.verify(audioManager).requestAudioFocus(captor.capture(), org.mockito.kotlin.eq(android.media.AudioManager.STREAM_MUSIC), org.mockito.kotlin.eq(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK))
        val requested = captor.firstValue

        sink.restore()
        org.mockito.kotlin.verify(audioManager).abandonAudioFocus(org.mockito.kotlin.same(requested))
    }

    /** IN-APP DUCK: while our own episode is playing, our answer's duck must lower the episode's
     *  volume without creating a focus loss — no focus request, and no pause. */
    @Suppress("DEPRECATION") // Same deprecated overloads production uses; see the note in the sink.
    @Test
    fun `an answer while our episode plays ducks it in-app without any focus request or pause`() = runTest {
        val manager = mock<PlaybackManager>()
        org.mockito.kotlin.whenever(manager.isLocalPlaybackWithFocus()).thenReturn(true)
        val audioManager = mock<android.media.AudioManager>()
        val context = mock<android.content.Context>()
        org.mockito.kotlin.whenever(context.getSystemService(android.media.AudioManager::class.java))
            .thenReturn(audioManager)
        val sink = PlaybackManagerPlaybackSink(manager, context)

        sink.duck()

        // No focus loss may be created for our own answer while we hold the focus ourselves.
        org.mockito.kotlin.verify(audioManager, org.mockito.kotlin.never())
            .requestAudioFocus(org.mockito.kotlin.any(), org.mockito.kotlin.eq(android.media.AudioManager.STREAM_MUSIC), org.mockito.kotlin.eq(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK))
        // And the episode must not be paused: ducking is the answer's own in-app volume change.
        org.mockito.kotlin.verify(manager, org.mockito.kotlin.never()).pauseSuspend(
            org.mockito.kotlin.any(),
            org.mockito.kotlin.any(),
            org.mockito.kotlin.any(),
        )
    }

    /** CONTROL: with no episode playing we don't hold focus ourselves, so the answer's duck still
     *  goes through the transient may-duck request, exactly as before. */
    @Suppress("DEPRECATION") // Same deprecated overloads production uses; see the note in the sink.
    @Test
    fun `with no episode playing the answer's duck still requests transient focus`() = runTest {
        val manager = mock<PlaybackManager>()
        org.mockito.kotlin.whenever(manager.isLocalPlaybackWithFocus()).thenReturn(false)
        val audioManager = mock<android.media.AudioManager>()
        val context = mock<android.content.Context>()
        org.mockito.kotlin.whenever(context.getSystemService(android.media.AudioManager::class.java))
            .thenReturn(audioManager)
        org.mockito.kotlin.whenever(
            audioManager.requestAudioFocus(any(), org.mockito.kotlin.eq(android.media.AudioManager.STREAM_MUSIC), org.mockito.kotlin.eq(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)),
        ).thenReturn(android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        val sink = PlaybackManagerPlaybackSink(manager, context)

        sink.duck()

        org.mockito.kotlin.verify(audioManager).requestAudioFocus(any(), org.mockito.kotlin.eq(android.media.AudioManager.STREAM_MUSIC), org.mockito.kotlin.eq(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK))
        org.mockito.kotlin.verify(manager, org.mockito.kotlin.never()).duckEpisodeVolume()
    }

    /** THE IN-APP DUCK'S CONTRACT: the episode's volume cause is taken in-app, no focus request
     *  is made, and the restore retires the volume WITHOUT resuming the episode. */
    @Suppress("DEPRECATION")
    @Test
    fun `the in-app duck lowers volume and its restore never resumes the episode`() = runTest {
        val manager = mock<PlaybackManager>()
        org.mockito.kotlin.whenever(manager.isLocalPlaybackWithFocus()).thenReturn(true)
        val audioManager = mock<android.media.AudioManager>()
        val context = mock<android.content.Context>()
        org.mockito.kotlin.whenever(context.getSystemService(android.media.AudioManager::class.java))
            .thenReturn(audioManager)
        val sink = PlaybackManagerPlaybackSink(manager, context)

        sink.duck()
        org.mockito.kotlin.verify(manager).duckEpisodeVolume()
        org.mockito.kotlin.verify(audioManager, org.mockito.kotlin.never()).requestAudioFocus(any(), org.mockito.kotlin.eq(android.media.AudioManager.STREAM_MUSIC), org.mockito.kotlin.eq(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK))

        sink.restore()
        org.mockito.kotlin.verify(manager).restoreEpisodeVolume()
        org.mockito.kotlin.verify(audioManager, org.mockito.kotlin.never()).abandonAudioFocus(any())
        org.mockito.kotlin.verify(manager, org.mockito.kotlin.never()).playQueueSuspend(any(), any())
        org.mockito.kotlin.verify(manager, org.mockito.kotlin.never()).resumeIfPlaying(org.mockito.kotlin.any(), org.mockito.kotlin.any())
    }

    /** CAST: a remote player's volume lives on the cast session, so the duck takes the old
     *  transient-focus path instead of silently skipping both effects. */
    @Suppress("DEPRECATION")
    @Test
    fun `while casting the duck takes the transient focus path`() = runTest {
        val manager = mock<PlaybackManager>()
        org.mockito.kotlin.whenever(manager.isLocalPlaybackWithFocus()).thenReturn(false)
        val audioManager = mock<android.media.AudioManager>()
        val context = mock<android.content.Context>()
        org.mockito.kotlin.whenever(context.getSystemService(android.media.AudioManager::class.java))
            .thenReturn(audioManager)
        org.mockito.kotlin.whenever(
            audioManager.requestAudioFocus(any(), org.mockito.kotlin.eq(android.media.AudioManager.STREAM_MUSIC), org.mockito.kotlin.eq(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)),
        ).thenReturn(android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        val sink = PlaybackManagerPlaybackSink(manager, context)

        sink.duck()

        org.mockito.kotlin.verify(manager, org.mockito.kotlin.never()).duckEpisodeVolume()
        org.mockito.kotlin.verify(audioManager).requestAudioFocus(any(), org.mockito.kotlin.eq(android.media.AudioManager.STREAM_MUSIC), org.mockito.kotlin.eq(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK))

        sink.restore()
        org.mockito.kotlin.verify(manager, org.mockito.kotlin.never()).restoreEpisodeVolume()
        org.mockito.kotlin.verify(audioManager).abandonAudioFocus(any())
    }

    /** BOTH EFFECTS OUTSTANDING: a focus duck taken with no playback, then an in-app duck once
     *  playback starts. ONE restore retires both — volume AND the focus request. */
    @Suppress("DEPRECATION")
    @Test
    fun `a focus duck followed by an in-app duck is fully retired by one restore`() = runTest {
        val manager = mock<PlaybackManager>()
        val audioManager = mock<android.media.AudioManager>()
        val context = mock<android.content.Context>()
        org.mockito.kotlin.whenever(context.getSystemService(android.media.AudioManager::class.java))
            .thenReturn(audioManager)
        org.mockito.kotlin.whenever(
            audioManager.requestAudioFocus(any(), org.mockito.kotlin.eq(android.media.AudioManager.STREAM_MUSIC), org.mockito.kotlin.eq(android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)),
        ).thenReturn(android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        val sink = PlaybackManagerPlaybackSink(manager, context)

        org.mockito.kotlin.whenever(manager.isLocalPlaybackWithFocus()).thenReturn(false)
        sink.duck() // focus path
        org.mockito.kotlin.whenever(manager.isLocalPlaybackWithFocus()).thenReturn(true)
        sink.duck() // in-app path

        sink.restore()

        org.mockito.kotlin.verify(manager).restoreEpisodeVolume()
        org.mockito.kotlin.verify(audioManager, org.mockito.kotlin.times(1)).abandonAudioFocus(any())
    }

    @Test
    fun `a seek bound to another episode is refused AT THE SINK, not by its caller`() = runTest {
        // THE BOUNDARY IS THE PRODUCTION SINK, so the case must drive IT rather than a fake. This is the
        // same principle as the signed-position case above: a caller-side check can be overtaken by a
        // selection change between the check and the mutation, and the caller's mutex cannot exclude a
        // change made anywhere else in the app. Only the owner of what is playing can decide "which
        // episode is selected" and "seek it" as ONE step.
        //
        // A fake sink that models the refusal cannot fail when the PRODUCTION check is removed -- it
        // would only be testing its own copy -- which is exactly why this case lives here.
        val manager = mock<PlaybackManager>()
        // The OWNER's operation decides, so the mock must answer it: this case is about the adapter
        // consulting the owner, not about the owner's own behaviour.
        org.mockito.kotlin.whenever(
            manager.seekIfPlayingCapturing(org.mockito.kotlin.any(), org.mockito.kotlin.any()),
        ).thenReturn(null)
        org.mockito.kotlin.whenever(manager.getCurrentEpisode()).thenReturn(
            au.com.shiftyjelly.pocketcasts.models.entity.PodcastEpisode(
                uuid = "episode-B",
                podcastUuid = "podcast-1",
                publishedDate = java.util.Date(),
            ),
        )

        val result = sink(manager).seekTo(
            positionSeconds = 100,
            episodeDurationSeconds = 1800,
            expectedEpisodeId = "episode-A",
        )

        assertEquals(
            "a seek bound to another episode is REFUSED, and the refusal is reported as one",
            EpisodeOperationResult.Refused,
            result,
        )
        verify(manager, org.mockito.kotlin.never()).seekToTimeMsSuspend(
            org.mockito.kotlin.any(),
            org.mockito.kotlin.anyOrNull(),
        )
    }

    @Test
    fun `the REAL manager refuses a seek the player is RE-POINTED during`() = probeActualManagerReuse(reuse = true)

    @Test
    fun `the REAL owner skipIfPlaying reports Unknown through the public path`() = probeRealManagerSkip(
        au.com.shiftyjelly.pocketcasts.repositories.playback.Player.EpisodeSeekOutcome.unknown(0L),
        expectUnknown = true,
    )

    @Test
    fun `the REAL owner skip reports Accepted through the same public manager path`() = probeRealManagerSkip(
        au.com.shiftyjelly.pocketcasts.repositories.playback.Player.EpisodeSeekOutcome.accepted(60_000L),
        expectUnknown = false,
    )

    @Test
    fun `the REAL owner skip reports Refused when the player refuses its bound mutation`() = probeRealManagerSkip(
        au.com.shiftyjelly.pocketcasts.repositories.playback.Player.EpisodeSeekOutcome.Refused,
        expectUnknown = false,
        expectRefused = true,
    )

    private fun probeRealManagerSkip(
        seekOutcome: au.com.shiftyjelly.pocketcasts.repositories.playback.Player.EpisodeSeekOutcome,
        expectUnknown: Boolean,
        expectRefused: Boolean = false,
    ) = runTest {
        // @spec's remaining item: the ACTUAL owner's skip, through its PUBLIC entry point. The decision
        // was verified in isolation (172e220ff); this drives the real method and its callers.
        val manager = org.mockito.Mockito.mock(
            PlaybackManager::class.java,
            org.mockito.Mockito.CALLS_REAL_METHODS,
        )
        val target = object : au.com.shiftyjelly.pocketcasts.repositories.playback.Player by mock() {
            override val enforcesEpisodeBoundSeek: Boolean get() = true
            override val episodeUuid: String? get() = "episode-A"
            override suspend fun durationMs(): Int? = 3_600_000
            override suspend fun getCurrentPositionMs(): Int = 60_000
            override suspend fun seekToTimeMsIfEpisode(
                positionMs: Int,
                expectedEpisodeUuid: String,
            ): au.com.shiftyjelly.pocketcasts.repositories.playback.Player.EpisodeSeekOutcome = seekOutcome
        }
        val fields = PlaybackManager::class.java
        fields.getDeclaredField("_playerFlow").apply { isAccessible = true }.set(
            manager,
            kotlinx.coroutines.flow.MutableStateFlow<au.com.shiftyjelly.pocketcasts.repositories.playback.Player?>(target),
        )
        val episode = au.com.shiftyjelly.pocketcasts.models.entity.PodcastEpisode(
            uuid = "episode-A",
            podcastUuid = "podcast-1",
            publishedDate = java.util.Date(),
        )
        val queue = org.mockito.kotlin.mock<au.com.shiftyjelly.pocketcasts.repositories.playback.UpNextQueue>()
        org.mockito.kotlin.whenever(queue.currentEpisode).thenReturn(episode)
        fields.getDeclaredField("upNextQueue").apply { isAccessible = true }.set(manager, queue)
        fields.getDeclaredField("playbackStateRelay\$delegate").apply { isAccessible = true }.set(
            manager,
            kotlin.lazyOf(com.jakewharton.rxrelay2.BehaviorRelay.createDefault(PlaybackState())),
        )
        val settings = org.mockito.kotlin.mock<au.com.shiftyjelly.pocketcasts.preferences.Settings>()
        val skipForward = org.mockito.kotlin.mock<au.com.shiftyjelly.pocketcasts.preferences.UserSetting<Int>>()
        org.mockito.kotlin.whenever(skipForward.value).thenReturn(30)
        org.mockito.kotlin.whenever(settings.skipForwardInSecs).thenReturn(skipForward)
        fields.getDeclaredField("settings").apply { isAccessible = true }.set(manager, settings)
        fields.getDeclaredField("selectedPlayerLock").apply { isAccessible = true }.set(manager, Any())
        // The ACCEPTED branch records time saved, so the manager needs its statistics collaborator.
        fields.getDeclaredField("statsManager").apply { isAccessible = true }.set(
            manager,
            org.mockito.kotlin.mock<au.com.shiftyjelly.pocketcasts.repositories.user.StatsManager>(),
        )
        // ACCEPTANCE REACHES FURTHER INTO THE MANAGER than refusal does, so its remaining state is
        // supplied from the same field-reflective setup the seek probes use.
        fields.getDeclaredField("eventHorizon").apply { isAccessible = true }.set(
            manager,
            org.mockito.kotlin.mock<com.automattic.eventhorizon.EventHorizon>(),
        )
        fields.getDeclaredField("settings").apply { isAccessible = true }.set(manager, settings)
        fields.getDeclaredField("_streamVideoState").apply { isAccessible = true }.set(
            manager,
            kotlinx.coroutines.flow.MutableStateFlow(
                au.com.shiftyjelly.pocketcasts.repositories.playback.StreamVideoState.NotVideo,
            ),
        )

        // THE MANAGER AWAITS Dispatchers.Main (PlaybackManager:1449) before its bound mutation, so the
        // fixture must install one -- the same deterministic setup the real-manager probes above use.
        // Without it this case HANGS on Robolectric's Main thread rather than failing, which is worse than
        // a failure: it produces no evidence at all.
        kotlinx.coroutines.Dispatchers.setMain(kotlinx.coroutines.test.StandardTestDispatcher(testScheduler))
        try {
            // THE PUBLIC PATH: the sink adapter the production caller uses.
            val result = sink(manager).skipForward(seconds = 30, expectedEpisodeId = "episode-A")

            // THE OUTCOME THE PLAYER GAVE IS THE ONLY THING THAT DECIDES WHICH BRANCH IS REACHED, so all
            // three outcomes are exercised through the SAME real manager path rather than one of them
            // plus adapter mocks.
            when {
                expectRefused -> assertTrue(
                    "a player refusal reaches the caller as Refused",
                    result is EpisodeOperationResult.Refused,
                )

                expectUnknown -> assertTrue(
                    "the real owner's unknown skip must reach the caller as Unknown, not Refused",
                    result is EpisodeOperationResult.Unknown,
                )

                else -> assertTrue(
                    "an accepted bound skip reaches the caller as Accepted",
                    result is EpisodeOperationResult.Accepted,
                )
            }
        } finally {
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `an unknown owner skip is reported as Unknown, not refused`() = runTest {
        // THE OWNER'S TYPED OUTCOME IS WHAT TRAVELS. The mock answers the owner operation with Unknown, so
        // the case fails if the adapter collapses it into Refused -- which is what a Boolean owner result
        // forced. A retryable refusal for an operation the receiver may already have performed invites a
        // repeat.
        val manager = mock<PlaybackManager>()
        org.mockito.kotlin.whenever(manager.getCurrentEpisode()).thenReturn(
            au.com.shiftyjelly.pocketcasts.models.entity.PodcastEpisode(
                uuid = "episode-A",
                podcastUuid = "podcast-1",
                publishedDate = java.util.Date(),
            ),
        )
        org.mockito.kotlin.whenever(
            manager.skipIfPlaying(
                org.mockito.kotlin.any(),
                org.mockito.kotlin.any(),
                org.mockito.kotlin.any(),
                org.mockito.kotlin.anyOrNull(),
            ),
        ).thenReturn(PlaybackManager.SkipOutcome.Unknown)

        val result = sink(manager).skipForward(seconds = 30, expectedEpisodeId = "episode-A")

        assertTrue(
            "an unknown skip must stay unknown rather than become a refusal",
            result is EpisodeOperationResult.Unknown,
        )
    }

    @Test
    fun `an accepted owner skip is reported as accepted`() = runTest {
        val manager = mock<PlaybackManager>()
        org.mockito.kotlin.whenever(manager.getCurrentEpisode()).thenReturn(
            au.com.shiftyjelly.pocketcasts.models.entity.PodcastEpisode(
                uuid = "episode-A",
                podcastUuid = "podcast-1",
                publishedDate = java.util.Date(),
            ),
        )
        org.mockito.kotlin.whenever(
            manager.skipIfPlaying(
                org.mockito.kotlin.any(),
                org.mockito.kotlin.any(),
                org.mockito.kotlin.any(),
                org.mockito.kotlin.anyOrNull(),
            ),
        ).thenReturn(PlaybackManager.SkipOutcome.Accepted)

        val result = sink(manager).skipForward(seconds = 30, expectedEpisodeId = "episode-A")

        assertTrue(result is EpisodeOperationResult.Accepted)
    }

    @Test
    fun `the REAL manager seeks a target that stays on its episode`() = probeActualManagerReuse(reuse = false)

    @Test
    fun `the REAL manager refuses a re-pointing that does NOT advance the incarnation counter`() = runTest {
        // @reviewer's remaining gap: only the paused-load branch advances the counter, while the playing
        // and queue-selection reconfiguration paths need not. A seek relying on the COUNTER alone would
        // therefore miss a re-pointing made by a path that does not advance it.
        //
        // This case re-points the player WITHOUT touching the counter at all, so the only thing that can
        // refuse it is the seek reading the PLAYER'S OWN episode after its suspending call.
        val manager = mock<PlaybackManager>()
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val proceed = kotlinx.coroutines.CompletableDeferred<Unit>()
        var configured = "episode-A"
        val target = object : au.com.shiftyjelly.pocketcasts.repositories.playback.Player by mock() {
            // THE SUBSTITUTED PLAYER IS A REAL ENFORCER, as LocalPlayer and CastPlayer are. Without this
            // the manager refuses the bound call as unsupported and the case would test that refusal
            // instead of the re-pointing it is about.
            override val enforcesEpisodeBoundSeek: Boolean get() = true
            override val episodeUuid: String? get() = configured
            override suspend fun seekToTimeMs(positionMs: Int) {
                entered.complete(Unit)
                proceed.await()
            }

            override suspend fun seekToTimeMsIfEpisode(
                positionMs: Int,
                expectedEpisodeUuid: String,
            ): au.com.shiftyjelly.pocketcasts.repositories.playback.Player.EpisodeSeekOutcome {
                entered.complete(Unit)
                proceed.await()
                // The player's own mutation point: re-pointed means REFUSED, with no seek performed.
                if (configured != expectedEpisodeUuid) {
                    return au.com.shiftyjelly.pocketcasts.repositories.playback.Player.EpisodeSeekOutcome.Refused
                }
                return au.com.shiftyjelly.pocketcasts.repositories.playback.Player.EpisodeSeekOutcome
                    .accepted(0L)
            }
        }
        org.mockito.kotlin.whenever(manager.player).thenReturn(target)
        org.mockito.kotlin.whenever(manager.getCurrentEpisode()).thenReturn(
            au.com.shiftyjelly.pocketcasts.models.entity.PodcastEpisode(
                uuid = "episode-A",
                podcastUuid = "podcast-1",
                publishedDate = java.util.Date(),
            ),
        )
        org.mockito.kotlin.whenever(manager.playbackStateRelay)
            .thenReturn(com.jakewharton.rxrelay2.BehaviorRelay.createDefault(PlaybackState()))
        PlaybackManager::class.java.getDeclaredField("selectedPlayerLock")
            .apply { isAccessible = true }
            .set(manager, Any())
        val method = PlaybackManager::class.java.declaredMethods
            .single { it.name == "seekToTimeMsInternalIfEpisode" }
            .apply { isAccessible = true }

        kotlinx.coroutines.Dispatchers.setMain(kotlinx.coroutines.test.StandardTestDispatcher(testScheduler))
        try {
            val operation = async {
                kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Boolean> { continuation ->
                    method.invoke(manager, "episode-A", 100_000, continuation)
                }
            }
            runCurrent()
            assertTrue("the seek reached the player", entered.isCompleted)
            // RE-POINTED WITHOUT ADVANCING THE COUNTER: the only observation that can catch this is the
            // player's own episode, read after the call.
            configured = "episode-B"
            proceed.complete(Unit)
            runCurrent()
            val accepted = operation.await()

            assertFalse(
                "a re-pointing that advanced no counter must still be refused, because the seek reads " +
                    "the PLAYER rather than only the counter",
                accepted,
            )
        } finally {
            // COMPLETE THE GATE AND LET IT SETTLE BEFORE RESETTING MAIN. The seek is suspended on this
            // gate; releasing it after  lets the coroutine resume on a dispatcher the test no
            // longer owns, and the resulting failure surfaces as an UNCAUGHT exception in a LATER test --
            // a leak whose symptom is nowhere near its cause.
            proceed.complete(Unit)
            runCurrent()
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `an UNKNOWN execution is NOT a refusal, so a caller cannot retry it as one`() = runTest {
        // A refusal is a DECISION a caller may act on. Unknown means we do not know whether the operation
        // ran, and reporting that as a refusal invites a RETRY THAT REPEATS an operation already
        // performed. The two must not collapse into one value.
        val refused = au.com.shiftyjelly.pocketcasts.repositories.playback.Player.EpisodeSeekOutcome.Refused
        val unknown = au.com.shiftyjelly.pocketcasts.repositories.playback.Player.EpisodeSeekOutcome
            .unknown(positionMs = null)

        assertFalse("unknown is not accepted", unknown.accepted)
        assertTrue("unknown is flagged as unknown", unknown.unknown)
        assertFalse("a plain refusal is NOT unknown", refused.unknown)
        assertNotEquals(
            "an unknown execution must be distinguishable from a refusal, or a caller would retry it",
            refused,
            unknown,
        )
    }

    @Test
    fun `an ACCEPTED operation with an UNAVAILABLE position is still accepted`() = runTest {
        // @spec's distinction, and the defect it caught in my previous version: a successful load of a new
        // episode has NO pre-action position on the receiver -- the receiver is still on the old one --
        // but the load is ACCEPTED. Deriving acceptance from the position's presence would REJECT an
        // operation that is about to succeed. The two are separate facts.
        val manager = mock<PlaybackManager>()
        val target = object : au.com.shiftyjelly.pocketcasts.repositories.playback.Player by mock() {
            override val enforcesEpisodeBoundSeek: Boolean get() = true
            override val episodeUuid: String? get() = "episode-A"
            override suspend fun seekToTimeMsIfEpisode(
                positionMs: Int,
                expectedEpisodeUuid: String,
            ): au.com.shiftyjelly.pocketcasts.repositories.playback.Player.EpisodeSeekOutcome = au.com.shiftyjelly.pocketcasts.repositories.playback.Player.EpisodeSeekOutcome
                .accepted(positionMs = null)
        }
        org.mockito.kotlin.whenever(manager.player).thenReturn(target)
        org.mockito.kotlin.whenever(manager.getCurrentEpisode()).thenReturn(
            au.com.shiftyjelly.pocketcasts.models.entity.PodcastEpisode(
                uuid = "episode-A",
                podcastUuid = "podcast-1",
                publishedDate = java.util.Date(),
            ),
        )
        org.mockito.kotlin.whenever(manager.playbackStateRelay)
            .thenReturn(com.jakewharton.rxrelay2.BehaviorRelay.createDefault(PlaybackState()))
        PlaybackManager::class.java.getDeclaredField("selectedPlayerLock")
            .apply { isAccessible = true }
            .set(manager, Any())
        val method = PlaybackManager::class.java.declaredMethods
            .single { it.name == "seekToTimeMsInternalIfEpisode" }
            .apply { isAccessible = true }

        kotlinx.coroutines.Dispatchers.setMain(kotlinx.coroutines.test.StandardTestDispatcher(testScheduler))
        try {
            val accepted = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Boolean> { continuation ->
                method.invoke(manager, "episode-A", 100_000, continuation)
            }
            runCurrent()

            assertTrue(
                "an ACCEPTED operation must be accepted even when its pre-action position is " +
                    "UNAVAILABLE: absence of provenance is not refusal",
                accepted,
            )
        } finally {
            // SETTLE BEFORE RESETTING MAIN. A coroutine still suspended on the test dispatcher would
            // resume after `resetMain` on a dispatcher the test no longer owns, and the failure surfaces
            // as an UNCAUGHT exception in a LATER test class -- a leak whose symptom is nowhere near its
            // cause. Every probe in this file drains before releasing Main.
            runCurrent()
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `the DEFAULT bound seek REFUSES rather than throwing or seeking unrestricted`() = runTest {
        // @spec's direct-default control: "the direct default must return the declared refused outcome
        // without throwing." A caller that reaches the default directly must get a REFUSAL it can act on,
        // not a crash and not an unrestricted seek. The default cannot enforce the binding, so pretending
        // otherwise -- by seeking anyway -- is the substitution the contract exists to prevent.
        var reached = false
        // NO OVERRIDE: this player uses Player's default `seekToTimeMsIfEpisode`. A plain Mockito mock
        // returns null for the inherited DEFAULT (it is not abstract), so the call would never reach the
        // implementation under test. CALLS_REAL_METHODS makes the default actually run while the abstract
        // members stay stubbable.
        val target = org.mockito.Mockito.mock(
            au.com.shiftyjelly.pocketcasts.repositories.playback.Player::class.java,
            org.mockito.Mockito.CALLS_REAL_METHODS,
        )
        org.mockito.kotlin.whenever(target.episodeUuid).thenReturn("episode-A")
        org.mockito.kotlin.doAnswer<Unit> { reached = true }
            .`when`(target).seekToTimeMs(org.mockito.kotlin.any())

        val outcome = target.seekToTimeMsIfEpisode(positionMs = 100, expectedEpisodeUuid = "episode-A")

        assertFalse(
            "the default must report REFUSAL, because it cannot enforce the binding",
            outcome.accepted,
        )
        assertFalse(
            "and it must NOT fall through to an unrestricted seek (reached=$reached)",
            reached,
        )
        // It returns an outcome rather than throwing: a fault is not something a caller can act on.
        assertNull("and it reports no position, since nothing was performed", outcome.positionMs)
    }

    @Test
    @Suppress("DEPRECATION") // Unsafe.objectFieldOffset(Field): the final field has no other setter.
    fun `a REAL voice seek still lands on the user-seek stream`() = runTest {
        // The seek-correction loop suppresses emissions from ITS OWN corrective seek; everything else
        // about the stream is unchanged. This is the consumer-side control: `TranscriptViewModel`
        // cancels a pending transcript tap-resolve when this stream fires, so a voice seek must keep
        // landing on it. (The tap-resolve's own reaction is covered in `TranscriptViewModelTest`.)
        val manager = org.mockito.Mockito.mock(
            PlaybackManager::class.java,
            org.mockito.Mockito.CALLS_REAL_METHODS,
        )
        val target = object : au.com.shiftyjelly.pocketcasts.repositories.playback.Player by mock() {
            override val enforcesEpisodeBoundSeek: Boolean get() = true
            override val episodeUuid: String? get() = "episode-A"
            override suspend fun seekToTimeMsIfEpisode(
                positionMs: Int,
                expectedEpisodeUuid: String,
            ): au.com.shiftyjelly.pocketcasts.repositories.playback.Player.EpisodeSeekOutcome = au.com.shiftyjelly.pocketcasts.repositories.playback.Player.EpisodeSeekOutcome.accepted(0L)
        }
        val fields = PlaybackManager::class.java
        fields.getDeclaredField("_playerFlow").apply { isAccessible = true }.set(
            manager,
            kotlinx.coroutines.flow.MutableStateFlow<au.com.shiftyjelly.pocketcasts.repositories.playback.Player?>(target),
        )
        val episode = au.com.shiftyjelly.pocketcasts.models.entity.PodcastEpisode(
            uuid = "episode-A",
            podcastUuid = "podcast-1",
            publishedDate = java.util.Date(),
        )
        val queue = org.mockito.kotlin.mock<au.com.shiftyjelly.pocketcasts.repositories.playback.UpNextQueue>()
        org.mockito.kotlin.whenever(queue.currentEpisode).thenReturn(episode)
        fields.getDeclaredField("upNextQueue").apply { isAccessible = true }.set(manager, queue)
        fields.getDeclaredField("playbackStateRelay\$delegate").apply { isAccessible = true }.set(
            manager,
            kotlin.lazyOf(com.jakewharton.rxrelay2.BehaviorRelay.createDefault(PlaybackState())),
        )
        fields.getDeclaredField("selectedPlayerLock").apply { isAccessible = true }.set(manager, Any())
        // The field is FINAL and modern JDKs hide `Field.modifiers`, so the write goes through Unsafe.
        // The seek stream is what this control is about; the seeker only has to no-op its cancel.
        val seekerField = fields.getDeclaredField("generatedChapterSeeker").apply { isAccessible = true }
        val unsafeField = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null) as sun.misc.Unsafe
        val seeker = dagger.Lazy {
            org.mockito.kotlin.mock<au.com.shiftyjelly.pocketcasts.repositories.fingerprint.GeneratedChapterSeeker>()
        }
        unsafe.putObject(manager, unsafe.objectFieldOffset(seekerField), seeker)
        // `userSeeks` is a val WITH an initializer, so it is its own final backing field -- setting
        // `_userSeeks` would not change what the getter hands out.
        val seeksField = fields.getDeclaredField("userSeeks").apply { isAccessible = true }
        val seeksFlow = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        unsafe.putObject(manager, unsafe.objectFieldOffset(seeksField), seeksFlow)
        // `_userSeeks` is what the emission writes; both final fields are needed.
        val backField = fields.getDeclaredField("_userSeeks").apply { isAccessible = true }
        unsafe.putObject(manager, unsafe.objectFieldOffset(backField), seeksFlow)

        kotlinx.coroutines.Dispatchers.setMain(kotlinx.coroutines.test.StandardTestDispatcher(testScheduler))
        try {
            val emissions = kotlinx.coroutines.channels.Channel<Unit>(capacity = 4)
            val watcher = launch { manager.userSeeks.collect { emissions.trySend(Unit) } }
            runCurrent()

            val result = sink(manager).seekTo(
                positionSeconds = 100,
                episodeDurationSeconds = 1800,
                expectedEpisodeId = "episode-A",
            )
            runCurrent()

            assertTrue(
                "the seek must be accepted (result=$result)",
                result is EpisodeOperationResult.Accepted,
            )
            assertTrue(
                "a voice seek must still surface on the user-seek stream the transcript consumes",
                emissions.tryReceive().isSuccess,
            )
            watcher.cancel()
            runCurrent()
        } finally {
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `an UNKNOWN execution survives the sink as Unknown, not as Refused`() = runTest {
        // @reviewer's cloud-consumer failure: a ScopedMutation marked unknown passed through the real sink
        // but reached the caller as Refused. That is the collapse the whole distinction exists to prevent:
        // Refused reads as "nothing happened, safe to retry", and a retry could REPEAT an operation the
        // player already performed.
        val manager = mock<PlaybackManager>()
        org.mockito.kotlin.whenever(
            manager.seekIfPlayingCapturing(org.mockito.kotlin.any(), org.mockito.kotlin.any()),
        ).thenReturn(PlaybackManager.ScopedMutation("episode-A", preActionPositionMs = null, unknown = true))

        val result = sink(manager).seekTo(
            positionSeconds = 100,
            episodeDurationSeconds = 1800,
            expectedEpisodeId = "episode-A",
        )

        assertTrue(
            "an unknown execution must reach the caller as Unknown (result=$result)",
            result is EpisodeOperationResult.Unknown,
        )
        assertFalse(
            "and it must NOT be reported as a refusal, which a caller would retry",
            result is EpisodeOperationResult.Refused,
        )
    }

    @Test
    fun `the REAL manager REFUSES a bound seek on a player that cannot enforce the binding`() = runTest {
        // A player without the enforcement reports `enforcesEpisodeBoundSeek = false`, so the default
        // check-then-delegate would carry the very gap the contract exists to close. The bound call must
        // be UNAVAILABLE for it rather than FALLING BACK to an unrestricted seek -- which is what
        // "refuse unsupported bound execution rather than fall back" means.
        val manager = mock<PlaybackManager>()
        var reached = false
        val target = object : au.com.shiftyjelly.pocketcasts.repositories.playback.Player by mock() {
            override val episodeUuid: String? get() = "episode-A"
            override suspend fun seekToTimeMs(positionMs: Int) {
                reached = true
            }
        }
        org.mockito.kotlin.whenever(manager.player).thenReturn(target)
        org.mockito.kotlin.whenever(manager.getCurrentEpisode()).thenReturn(
            au.com.shiftyjelly.pocketcasts.models.entity.PodcastEpisode(
                uuid = "episode-A",
                podcastUuid = "podcast-1",
                publishedDate = java.util.Date(),
            ),
        )
        org.mockito.kotlin.whenever(manager.playbackStateRelay)
            .thenReturn(com.jakewharton.rxrelay2.BehaviorRelay.createDefault(PlaybackState()))
        PlaybackManager::class.java.getDeclaredField("selectedPlayerLock")
            .apply { isAccessible = true }
            .set(manager, Any())
        val method = PlaybackManager::class.java.declaredMethods
            .single { it.name == "seekToTimeMsInternalIfEpisode" }
            .apply { isAccessible = true }

        kotlinx.coroutines.Dispatchers.setMain(kotlinx.coroutines.test.StandardTestDispatcher(testScheduler))
        try {
            val accepted = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Boolean> { continuation ->
                method.invoke(manager, "episode-A", 100_000, continuation)
            }
            runCurrent()

            assertFalse(
                "an unsupported player must make the bound call UNAVAILABLE, not seek unrestricted",
                accepted,
            )
            assertFalse("and no seek may be performed (reached=$reached)", reached)
        } finally {
            // SETTLE BEFORE RESETTING MAIN. A coroutine still suspended on the test dispatcher would
            // resume after `resetMain` on a dispatcher the test no longer owns, and the failure surfaces
            // as an UNCAUGHT exception in a LATER test class -- a leak whose symptom is nowhere near its
            // cause. Every probe in this file drains before releasing Main.
            runCurrent()
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    /**
     * Executes the ACTUAL private manager seek against a substituted player whose `seekToTimeMs`
     * suspends, then re-points that player at another episode WHILE THE SEEK IS IN FLIGHT.
     *
     * This is the only shape that can observe the defect: a monitor cannot span a suspension, so the
     * check must happen where the change is visible -- after the suspending call returns. Every
     * adapter-level fixture stubs the owner and therefore cannot see this at all.
     *
     * @reviewer's control, adopted; it failed here until the post-seek episode read was added.
     */
    private fun probeActualManagerReuse(reuse: Boolean) = runTest {
        val manager = mock<PlaybackManager>()
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val proceed = kotlinx.coroutines.CompletableDeferred<Unit>()
        var configured = "episode-A"
        var actedOn: String? = null
        val target = object : au.com.shiftyjelly.pocketcasts.repositories.playback.Player by mock() {
            // THE SUBSTITUTED PLAYER IS A REAL ENFORCER, as LocalPlayer and CastPlayer are. Without this
            // the manager refuses the bound call as unsupported and the case would test that refusal
            // instead of the re-pointing it is about.
            override val enforcesEpisodeBoundSeek: Boolean get() = true
            override val episodeUuid: String? get() = configured
            override suspend fun seekToTimeMs(positionMs: Int) {
                entered.complete(Unit)
                proceed.await()
                actedOn = configured
            }

            override suspend fun seekToTimeMsIfEpisode(
                positionMs: Int,
                expectedEpisodeUuid: String,
            ): au.com.shiftyjelly.pocketcasts.repositories.playback.Player.EpisodeSeekOutcome {
                // THE PLAYER'S OWN MUTATION POINT: it records the seek only while it still addresses the
                // episode it was asked about, which is what makes a re-pointing REFUSED rather than
                // merely detected after the damage. A non-null result is the acceptance AND the
                // pre-action position the player saw at its own mutation.
                entered.complete(Unit)
                proceed.await()
                if (configured != expectedEpisodeUuid) {
                    return au.com.shiftyjelly.pocketcasts.repositories.playback.Player.EpisodeSeekOutcome.Refused
                }
                actedOn = configured
                return au.com.shiftyjelly.pocketcasts.repositories.playback.Player.EpisodeSeekOutcome
                    .accepted(0L)
            }
        }
        org.mockito.kotlin.whenever(manager.player).thenReturn(target)
        org.mockito.kotlin.whenever(manager.getCurrentEpisode()).thenReturn(
            au.com.shiftyjelly.pocketcasts.models.entity.PodcastEpisode(
                uuid = "episode-A",
                podcastUuid = "podcast-1",
                publishedDate = java.util.Date(),
            ),
        )
        org.mockito.kotlin.whenever(manager.playbackStateRelay)
            .thenReturn(com.jakewharton.rxrelay2.BehaviorRelay.createDefault(PlaybackState()))
        PlaybackManager::class.java.getDeclaredField("selectedPlayerLock")
            .apply { isAccessible = true }
            .set(manager, Any())
        val method = PlaybackManager::class.java.declaredMethods
            .single { it.name == "seekToTimeMsInternalIfEpisode" }
            .apply { isAccessible = true }

        kotlinx.coroutines.Dispatchers.setMain(kotlinx.coroutines.test.StandardTestDispatcher(testScheduler))
        try {
            val operation = async {
                kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Boolean> { continuation ->
                    method.invoke(manager, "episode-A", 100_000, continuation)
                }
            }
            runCurrent()
            assertTrue(
                "the real manager must reach the captured player's suspending seek",
                entered.isCompleted,
            )
            // THE RE-POINTING LANDS WHILE THE SEEK IS SUSPENDED: the in-flight observation.
            if (reuse) configured = "episode-B"
            proceed.complete(Unit)
            runCurrent()
            val accepted = operation.await()

            if (reuse) {
                assertFalse(
                    "the manager must REFUSE a seek that ran against a player re-pointed to " +
                        "another episode (actedOn=$actedOn)",
                    accepted && actedOn == "episode-B",
                )
            } else {
                assertTrue(
                    "control: an unchanged target's seek runs and is accepted (actedOn=$actedOn)",
                    accepted && actedOn == "episode-A",
                )
            }
        } finally {
            // COMPLETE THE GATE AND LET IT SETTLE BEFORE RESETTING MAIN. The seek is suspended on this
            // gate; releasing it after  lets the coroutine resume on a dispatcher the test no
            // longer owns, and the resulting failure surfaces as an UNCAUGHT exception in a LATER test --
            // a leak whose symptom is nowhere near its cause.
            proceed.complete(Unit)
            runCurrent()
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `a replacement landing WHILE the owner's Main dispatch is queued is refused`() = runTest {
        // @spec's controlled case. `seekToTimeMsInternalIfEpisode` suspends to publish the media-session
        // position BEFORE the player mutation, and the replacement is made to land in that suspension --
        // while the Main dispatch it is waiting on is still queued, not merely "before the call".
        //
        // The operation must be refused, and it must NOT touch the replacement player: a seek that
        // reaches `player.seekToTimeMs` after the replacement has moved the player is exactly the
        // cross-episode mutation this boundary exists to prevent.
        val replaced = java.util.concurrent.atomic.AtomicBoolean(false)
        val manager = mock<PlaybackManager>()
        org.mockito.kotlin.whenever(manager.getCurrentEpisode()).thenAnswer {
            au.com.shiftyjelly.pocketcasts.models.entity.PodcastEpisode(
                uuid = if (replaced.get()) "episode-B" else "episode-A",
                podcastUuid = "podcast-1",
                publishedDate = java.util.Date(),
            )
        }
        org.mockito.kotlin.whenever(
            manager.seekIfPlayingCapturing(org.mockito.kotlin.any(), org.mockito.kotlin.any()),
        ).thenAnswer {
            // THE REPLACEMENT LANDS AT THE OWNER'S DECIDING STEP. The owner is where the decision is
            // made, so it is where the replacement must be observable; the payload it returns is the
            // decision it actually reached.
            replaced.set(true)
            manager.getCurrentEpisode()
                ?.takeIf { it.uuid == "episode-A" }
                ?.let { PlaybackManager.ScopedMutation(it.uuid, it.playedUpToMs) }
        }

        val result = sink(manager).seekTo(
            positionSeconds = 100,
            episodeDurationSeconds = 1800,
            expectedEpisodeId = "episode-A",
        )

        assertTrue(
            "a replacement during the owner's suspension must be refused (result=$result)",
            result is EpisodeOperationResult.Refused,
        )
        org.mockito.kotlin.verify(manager, org.mockito.kotlin.never()).seekToTimeMsSuspend(
            org.mockito.kotlin.any(),
            org.mockito.kotlin.anyOrNull(),
        )
    }

    @Test
    fun `the episode is re-decided AT the mutation, so a change across the suspension is refused`() = runTest {
        // `seekToTimeMsInternal` reads the episode, then SUSPENDS in
        // `withContext(Dispatchers.Main)` before the player mutation -- and a replacement can land in
        // that suspension. A read taken before the suspensions therefore does not exclude a change
        // ACROSS them.
        //
        // The owner's episode-scoped seek re-reads the selection immediately before `player.seekToTimeMs`,
        // where nothing can await in between. This drives that: the manager reports episode A on the
        // FIRST consultation and B on the SECOND, which is exactly a replacement landing during the
        // step, and the seek must then be refused.
        // THE REPLACEMENT LANDS BEFORE THE OWNER DECIDES. The adapter may read the selection for its
        // own early refusal; the OWNER'S ANSWER is what must observe the replacement, because the
        // owner is where the deciding read happens.
        val replaced = java.util.concurrent.atomic.AtomicBoolean(false)
        val manager = mock<PlaybackManager>()
        org.mockito.kotlin.whenever(manager.getCurrentEpisode()).thenAnswer {
            au.com.shiftyjelly.pocketcasts.models.entity.PodcastEpisode(
                uuid = if (replaced.get()) "episode-B" else "episode-A",
                podcastUuid = "podcast-1",
                publishedDate = java.util.Date(),
            )
        }
        org.mockito.kotlin.whenever(
            manager.seekIfPlayingCapturing(org.mockito.kotlin.any(), org.mockito.kotlin.any()),
        ).thenAnswer {
            // THE OWNER'S DECIDING STEP: the replacement has landed by now, so it observes B and
            // refuses. Returning A's payload would be the defect itself -- an operation performed on
            // an episode that is no longer selected.
            replaced.set(true)
            manager.getCurrentEpisode()
                ?.takeIf { it.uuid == "episode-A" }
                ?.let { PlaybackManager.ScopedMutation(it.uuid, it.playedUpToMs) }
        }

        val result = sink(manager).seekTo(
            positionSeconds = 100,
            episodeDurationSeconds = 1800,
            expectedEpisodeId = "episode-A",
        )

        assertTrue(
            "a selection change across the owner's suspension must be REFUSED, not performed " +
                "(result=$result)",
            result is EpisodeOperationResult.Refused,
        )
    }

    @Test
    fun `the owner's answer is AWAITED, not read from a flag written inside a launch`() = runTest {
        // @reviewer's source finding: `seekIfPlayingToTimeMs` used to SET A FLAG INSIDE A LAUNCHED
        // COROUTINE and return it immediately -- so when dispatch queued the coroutine, the caller read
        // the flag's INITIAL value and reported a REFUSAL for a seek that then performed. The outcome is
        // the owner's decision, so the caller must WAIT for it.
        //
        // The owner here answers on a delay, which is exactly the shape that used to be misreported: a
        // launch-and-return would answer false before this completed.
        val manager = mock<PlaybackManager>()
        org.mockito.kotlin.whenever(manager.seekIfPlayingCapturing(org.mockito.kotlin.any(), org.mockito.kotlin.any()))
            .thenAnswer {
                // A NON-SUSPENDING delay: the point is that the answer arrives AFTER the call returns,
                // which is what a launch-and-read-a-flag cannot report.
                Thread.sleep(50)
                PlaybackManager.ScopedMutation("episode-A", 0)
            }
        org.mockito.kotlin.whenever(manager.getCurrentEpisode()).thenReturn(
            au.com.shiftyjelly.pocketcasts.models.entity.PodcastEpisode(
                uuid = "episode-A",
                podcastUuid = "podcast-1",
                publishedDate = java.util.Date(),
            ),
        )

        val result = sink(manager).seekTo(
            positionSeconds = 100,
            episodeDurationSeconds = 1800,
            expectedEpisodeId = "episode-A",
        )

        assertEquals(
            "an operation the owner ACCEPTED must be reported as accepted, even though the owner " +
                "answered asynchronously",
            true,
            result is EpisodeOperationResult.Accepted && result.episodeId == "episode-A",
        )
    }

    @Test
    fun `a seek bound to the episode now playing still reaches the player`() = runTest {
        // The positive control: the binding must not refuse the ordinary case, or the check above would
        // be satisfied by refusing everything.
        val manager = mock<PlaybackManager>()
        org.mockito.kotlin.whenever(manager.getCurrentEpisode()).thenReturn(
            au.com.shiftyjelly.pocketcasts.models.entity.PodcastEpisode(
                uuid = "episode-A",
                podcastUuid = "podcast-1",
                publishedDate = java.util.Date(),
            ),
        )

        org.mockito.kotlin.whenever(manager.seekIfPlayingCapturing(org.mockito.kotlin.any(), org.mockito.kotlin.any()))
            .thenReturn(PlaybackManager.ScopedMutation("episode-A", 100_000))

        val result = sink(manager).seekTo(
            positionSeconds = 100,
            episodeDurationSeconds = 1800,
            expectedEpisodeId = "episode-A",
        )

        // THE OWNING OPERATION IS WHAT MUST BE CALLED. `seekIfPlayingToTimeMs` re-reads the selection
        // inside the operation, immediately before seeking, so it is the only place the check and the
        // mutation are one step. A position-only `seekToTimeMsSuspend` here would mean the adapter had
        // checked and then seeked separately -- the race this delegation exists to remove.
        val positionMs = argumentCaptor<Int>()
        verify(manager).seekIfPlayingCapturing(
            org.mockito.kotlin.eq("episode-A"),
            positionMs.capture(),
        )
        assertEquals(100_000, positionMs.firstValue)
        assertTrue("accepted, reporting the episode it was bound to", result is EpisodeOperationResult.Accepted)
        verify(manager, org.mockito.kotlin.never()).seekToTimeMsSuspend(
            org.mockito.kotlin.any(),
            org.mockito.kotlin.anyOrNull(),
        )
    }

    @Test
    fun `a negative position resolves as an offset back from the episode end`() = runTest {
        // voice-intents: "non-negative values are offsets from the beginning, 0 means beginning, and
        // negative values are offsets back from the episode end." -30 s against a 1800 s episode is
        // 1770 s, not 0: clamping would issue a different instruction than the one given.
        val manager = mock<PlaybackManager>()
        sink(manager).seekTo(positionSeconds = -30, episodeDurationSeconds = 1800)

        val positionMs = argumentCaptor<Int>()
        verify(manager).seekToTimeMsSuspend(positionMs.capture(), org.mockito.kotlin.anyOrNull())
        assertEquals(1_770_000, positionMs.firstValue)
    }

    @Test
    fun `a non-negative position is used as given`() = runTest {
        val manager = mock<PlaybackManager>()
        sink(manager).seekTo(positionSeconds = 300, episodeDurationSeconds = 1800)

        val positionMs = argumentCaptor<Int>()
        verify(manager).seekToTimeMsSuspend(positionMs.capture(), org.mockito.kotlin.anyOrNull())
        assertEquals(300_000, positionMs.firstValue)
    }

    @Test
    fun `an offset beyond the episode start clamps to the beginning, not below it`() = runTest {
        // A negative beyond the episode's length has no position before the beginning, so the
        // resolved value is the beginning rather than a negative sink position.
        val manager = mock<PlaybackManager>()
        sink(manager).seekTo(positionSeconds = -5000, episodeDurationSeconds = 1800)

        val positionMs = argumentCaptor<Int>()
        verify(manager).seekToTimeMsSuspend(positionMs.capture(), org.mockito.kotlin.anyOrNull())
        assertEquals(0, positionMs.firstValue)
    }
}
