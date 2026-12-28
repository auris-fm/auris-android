package au.com.shiftyjelly.pocketcasts.repositories.playback

import android.content.Context
import au.com.shiftyjelly.pocketcasts.models.entity.BaseEpisode
import au.com.shiftyjelly.pocketcasts.models.entity.Podcast
import au.com.shiftyjelly.pocketcasts.models.to.PlaybackEffects
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.repositories.bookmark.BookmarkManager
import au.com.shiftyjelly.pocketcasts.repositories.chromecast.CastManager
import au.com.shiftyjelly.pocketcasts.repositories.download.DownloadQueue
import au.com.shiftyjelly.pocketcasts.repositories.fingerprint.GeneratedChapterSeeker
import au.com.shiftyjelly.pocketcasts.repositories.history.upnext.UpNextHistoryManager
import au.com.shiftyjelly.pocketcasts.repositories.notification.NotificationHelper
import au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackServiceErrorReporter
import au.com.shiftyjelly.pocketcasts.repositories.playlist.PlaylistManager
import au.com.shiftyjelly.pocketcasts.repositories.podcast.AlternateEnclosureManager
import au.com.shiftyjelly.pocketcasts.repositories.podcast.ChapterManager
import au.com.shiftyjelly.pocketcasts.repositories.podcast.EpisodeManager
import au.com.shiftyjelly.pocketcasts.repositories.podcast.PodcastManager
import au.com.shiftyjelly.pocketcasts.repositories.podcast.UserEpisodeManager
import au.com.shiftyjelly.pocketcasts.repositories.shownotes.ShowNotesManager
import au.com.shiftyjelly.pocketcasts.repositories.user.StatsManager
import com.automattic.android.tracks.crashlogging.CrashLogging
import com.automattic.eventhorizon.EventHorizon
import dagger.Lazy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * THE EFFECTIVE-VOLUME CONTRACT AT THE MANAGER: a REAL [PlaybackManager] with a FAKE PLAYER, so
 * the episode's ACTUAL volume and play state are asserted after each step, not a lambda list.
 * Our answer's duck and a third party's DUCK loss interleave in both orders without clobbering
 * each other, a NEVER loss pauses the episode while our duck is held, and the answer's restore
 * never resumes the episode.
 */
@RunWith(RobolectricTestRunner::class)
class PlaybackManagerEpisodeDuckVolumeTest {

    private lateinit var manager: PlaybackManager
    private lateinit var player: FakePlayer
    private var playerVolume = LocalPlayer.VOLUME_NORMAL
    private val localPlayingEvents = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
    private lateinit var managerScope: kotlinx.coroutines.CoroutineScope
    private lateinit var playerFactory: RecordingPlayerFactory
    private lateinit var castManagerMock: CastManager
    private var backgroundLaunchFailure: Throwable? = null
    private var backgroundFailureStack: String = ""

    @Before
    fun setUp() {
        playerVolume = LocalPlayer.VOLUME_NORMAL
        localPlayingEvents.clear()
        managerScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        backgroundLaunchFailure = null
        backgroundFailureStack = ""
        player = FakePlayer()
    }

    /** A hand-rolled fake: the volume write is REAL state, the pause is REAL state. */
    private inner class FakePlayer : Player {
        override val isRemote = false
        override val isStreaming = false
        override val filePath: String? = null
        override val url: String? = null
        override val episodeUuid: String? = null
        override val name = "fake"
        override val isDownloading = false
        override val onPlayerEvent: (Player, PlayerEvent) -> Unit = { _, _ -> }
        var duckVolume = LocalPlayer.VOLUME_NORMAL
        override suspend fun load(currentPositionMs: Int) {}
        override suspend fun getCurrentPositionMs() = 0
        var resumed = false
        override suspend fun play(currentPositionMs: Int) {
            resumed = true
        }
        override suspend fun pause() {
            playerPaused = true
        }
        override suspend fun stop() {}
        override suspend fun setPlaybackEffects(playbackEffects: PlaybackEffects) {}
        override suspend fun seekToTimeMs(positionMs: Int) {}
        override suspend fun isPlaying() = false
        override suspend fun isBuffering() = false
        override suspend fun durationMs(): Int? = null
        override suspend fun bufferedUpToMs() = 0
        override suspend fun bufferedPercentage() = 0
        override fun supportsTrimSilence() = false
        override fun supportsVolumeBoost() = false
        override fun supportsVideo() = false
        override fun setPodcast(podcast: Podcast?) {}
        override fun setEpisode(episode: BaseEpisode, preferStream: Boolean) {}
        override fun setVolume(volume: Float) {
            installedVolumeWriteThreadName = Thread.currentThread().name
            duckVolume = volume
            playerVolume = volume
        }
    }

    private var playerPaused = false

    /** Thread name captured by the currently installed (outer) fake player's setVolume. */
    private var installedVolumeWriteThreadName: String? = null

    /**
     * The PRODUCTION factory seam: the manager calls createSimplePlayer and, in production, gets a
     * SimplePlayer whose play path starts at the startVolume it was given. This fake builds the
     * LocalPlayer subclass with EXACTLY the startVolume it receives — so a test that never sees
     * createSimplePlayer called, or sees it called without a startVolume, cannot pass.
     */
    private inner class RecordingPlayerFactory : PlayerFactory {
        var created: FakeLocalPlayer? = null
        var createCalls = 0
        override fun createCastPlayer(onPlayerEvent: (Player, PlayerEvent) -> Unit): Player = error("cast player not expected")
        override fun createSimplePlayer(
            onPlayerEvent: (Player, PlayerEvent) -> Unit,
            startVolume: () -> Float,
        ): Player {
            createCalls++
            return FakeLocalPlayer(onPlayerEvent, startVolume).also { created = it }
        }
    }

    private val routedPublication = RecordingRoutedOutputPublication()
    private val registrar = RecordingRegistrar()

    @Test
    fun `playing publishes the routed output and pausing clears it`() {
        manager = buildManager()

        manager.onPlayerPlaying()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(
            "playback start must publish once (the platform's routed type, or null when Robolectric's shadow answers none)",
            1,
            routedPublication.published.size,
        )

        // onPlayerPaused hops to Dispatchers.Main: drive it from a side thread the way
        // awaitPlayerPaused does — blocking on this (Robolectric main) thread deadlocks.
        CoroutineScope(Dispatchers.Default).launch { manager.onPlayerPaused() }
        val deadline = System.currentTimeMillis() + 5_000
        while (routedPublication.published.size < 2 && System.currentTimeMillis() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(25)
        }
        assertEquals(
            "pausing must clear the publication",
            null,
            routedPublication.published.lastOrNull(),
        )

        // Mid-play reroute: the platform announces a playback configuration change while
        // the episode is still playing (the event that restores the route after a call). Playing again:
        kotlinx.coroutines.runBlocking { manager.onPlayerPlaying() }
        shadowOf(android.os.Looper.getMainLooper()).idle()
        manager.onPlaybackConfigChanged()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(
            "a playback config change while playing must re-publish",
            routedPublication.published.size >= 3,
        )
        assertEquals(
            "the re-publish carries the query's answer, not a clear",
            0,
            routedPublication.published.lastOrNull(),
        )
    }

    @Test
    fun `a cast player withdraws the local route instead of leaving it published`() {
        manager = buildManager()

        // Local playback publishes the phone's route.
        manager.onPlayerPlaying()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("local playback must publish", 1, routedPublication.published.size)

        // The player becomes a Cast player: the audio is leaving the phone, so the local route
        // must be withdrawn, not left in the slot.
        manager.player = CastPlayer(
            playbackStatsCollector = mock(),
            userEpisodeManager = mock(),
            onPlayerEvent = { _, _ -> },
        )
        manager.onPlayerPlaying()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(
            "switching to Cast must withdraw the stale local route",
            null,
            routedPublication.published.last(),
        )

        val countAfterCast = routedPublication.published.size
        manager.onPlaybackConfigChanged()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(
            "a config change while casting must publish null, not the phone's route",
            null,
            routedPublication.published.last(),
        )
        assertTrue("the config change must still report", routedPublication.published.size == countAfterCast + 1)
    }

    @Test
    fun `a playback config change while paused publishes nothing`() {
        manager = buildManager()

        CoroutineScope(Dispatchers.Default).launch { manager.onPlayerPaused() }
        val pauseDeadline = System.currentTimeMillis() + 5_000
        while (routedPublication.published.size < 1 && System.currentTimeMillis() < pauseDeadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(25)
        }
        val before = routedPublication.published.size
        manager.onPlaybackConfigChanged()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(
            "a paused episode must not republish on a playback config change",
            before,
            routedPublication.published.size,
        )
    }

    @kotlin.OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `shutdown keeps the listener registered and the next playback still republishes`() {
        // shutdown() -> stop() -> cancelPrefetchNextEpisode() touches WorkManager, which
        // Robolectric never initializes; the test initializer provides it.
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(org.robolectric.RuntimeEnvironment.getApplication())
        // Order-driven: run shutdown() on a dispatcher we control, no polling.
        val main = kotlinx.coroutines.test.UnconfinedTestDispatcher()
        Dispatchers.setMain(main)
        try {
            manager = buildManager()

            // onPlayerPlaying() is what sets the "playing" state the gate reads.
            manager.onPlayerPlaying()
            shadowOf(android.os.Looper.getMainLooper()).idle()
            kotlinx.coroutines.runBlocking { manager.shutdown() }
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue("shutdown must stop playback", !manager.isPlaying())

            manager.onPlayerPlaying()
            shadowOf(android.os.Looper.getMainLooper()).idle()
        } finally {
            Dispatchers.resetMain()
        }

        assertEquals(
            "the listener must be registered once and never unregistered",
            1,
            registrar.registered.size,
        )
        assertEquals("no unregister call may happen", 0, registrar.unregistered.size)

        // Drive the event through the callback the registrar actually holds: it must still
        // be wired to publication after shutdown and the replay.
        val publishedBefore = routedPublication.published.size
        registrar.registered.single().onPlaybackConfigChanged(mutableListOf())
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(
            "the registered callback must still republish after shutdown and replay",
            routedPublication.published.size == publishedBefore + 1,
        )
        assertEquals("the listener must still be the one we registered", 1, registrar.registered.size)
        assertEquals("no unregister call may happen", 0, registrar.unregistered.size)
    }

    private class RecordingRegistrar : au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackConfigRegistrar {
        val registered = mutableListOf<android.media.AudioManager.AudioPlaybackCallback>()
        val unregistered = mutableListOf<android.media.AudioManager.AudioPlaybackCallback>()
        override fun register(callback: android.media.AudioManager.AudioPlaybackCallback) {
            registered.add(callback)
        }
        override fun unregister(callback: android.media.AudioManager.AudioPlaybackCallback) {
            unregistered.add(callback)
        }
    }

    private class RecordingRoutedOutputPublication : au.com.shiftyjelly.pocketcasts.repositories.playback.RoutedOutputPublication {
        val published = mutableListOf<Int?>()
        override fun publish(routedType: Int?) {
            published.add(routedType)
        }
    }

    private fun buildManager(
        setting: au.com.shiftyjelly.pocketcasts.preferences.model.PlayOverNotificationSetting =
            au.com.shiftyjelly.pocketcasts.preferences.model.PlayOverNotificationSetting.NEVER,
    ): PlaybackManager {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val playOverNotificationSetting: au.com.shiftyjelly.pocketcasts.preferences.UserSetting<au.com.shiftyjelly.pocketcasts.preferences.model.PlayOverNotificationSetting> = mock {
            on { value } doReturn setting
        }
        val warnOnMeteredNetworkSetting: au.com.shiftyjelly.pocketcasts.preferences.UserSetting<Boolean> = mock {
            on { value } doReturn false
        }
        val audioOnlySetting: au.com.shiftyjelly.pocketcasts.preferences.UserSetting<Boolean> = mock {
            on { value } doReturn false
        }
        val globalEffectsSetting: au.com.shiftyjelly.pocketcasts.preferences.UserSetting<au.com.shiftyjelly.pocketcasts.models.to.PlaybackEffects> = mock {
            on { value } doReturn au.com.shiftyjelly.pocketcasts.models.to.PlaybackEffects()
        }
        val intelligentResumptionSetting: au.com.shiftyjelly.pocketcasts.preferences.UserSetting<Boolean> = mock {
            on { value } doReturn false
        }
        val settings: Settings = mock {
            on { playOverNotification }.doReturn(playOverNotificationSetting)
            on { warnOnMeteredNetwork }.doReturn(warnOnMeteredNetworkSetting)
            on { audioOnly }.doReturn(audioOnlySetting)
            on { globalPlaybackEffects }.doReturn(globalEffectsSetting)
            on { intelligentPlaybackResumption }.doReturn(intelligentResumptionSetting)
        }
        // onPlayerPlaying() needs a current episode to get past its early return.
        val duckTestEpisode: au.com.shiftyjelly.pocketcasts.models.entity.PodcastEpisode =
            au.com.shiftyjelly.pocketcasts.models.entity.PodcastEpisode(
                uuid = "duck-volume-episode",
                publishedDate = java.util.Date(),
            )
        val upNextQueue: UpNextQueue = mock {
            on { currentEpisode } doReturn duckTestEpisode
        }
        val episodeManager: EpisodeManager = mock()
        runBlocking {
            whenever(episodeManager.findByUuid(duckTestEpisode.uuid)).thenReturn(duckTestEpisode)
            whenever(episodeManager.findByUuidFlow(duckTestEpisode.uuid)).thenReturn(kotlinx.coroutines.flow.flowOf(duckTestEpisode))
        }
        val alternateEnclosureManager: AlternateEnclosureManager = mock {
            on { findForEpisode(duckTestEpisode.uuid) } doReturn emptyList<au.com.shiftyjelly.pocketcasts.models.entity.EpisodeAlternateEnclosure>()
        }
        playerFactory = RecordingPlayerFactory()
        castManagerMock = mock()
        org.mockito.kotlin.whenever { castManagerMock.isConnected() }.doReturn(false)
        return PlaybackManager(
            settings = settings,
            podcastManager = mock(),
            episodeManager = episodeManager,
            statsManager = mock(),
            playerManager = playerFactory,
            castManager = castManagerMock,
            application = context,
            playlistManager = mock(),
            downloadQueue = mock(),
            upNextQueue = upNextQueue,
            notificationHelper = mock(),
            userEpisodeManager = mock(),
            eventHorizon = mock<EventHorizon>(),
            syncManager = mock(),
            bookmarkManager = mock(),
            showNotesManager = mock(),
            chapterManager = mock(),
            sleepTimer = mock(),
            playbackManagerNetworkWatcherFactory = mock(),
            applicationScope = CoroutineScope(Dispatchers.Default),
            crashLogging = mock<CrashLogging>(),
            upNextHistoryManager = mock(),
            notificationManager = mock(),
            autoPlaySelector = mock(),
            browseTreeProvider = mock(),
            alternateEnclosureManager = alternateEnclosureManager,
            generatedChapterSeeker = mock<Lazy<GeneratedChapterSeeker>>(),
            playbackServiceErrorReporter = mock(),
            routedOutputPublication = java.util.Optional.of(routedPublication),
            playbackConfigRegistrar = registrar,
            routedOutputQuery = object : au.com.shiftyjelly.pocketcasts.repositories.playback.RoutedOutputQuery {
                override fun routedOutputType(): Int? = 0
            },
        ).also { it.player = player }
    }

    /** Poll without coroutines on this thread: this IS the Robolectric main thread, and a blocked
     *  coroutine here would starve the Dispatchers.Main hops the manager takes. */
    private fun awaitCondition(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(25)
        }
    }

    /** The pause() launch runs on Dispatchers.Default: the player's pause is awaited by poll. */
    private fun awaitPlayerPaused() = runBlocking {
        withTimeout(5_000) {
            while (!playerPaused) {
                kotlinx.coroutines.delay(25)
                shadowOf(android.os.Looper.getMainLooper()).idle()
            }
        }
    }

    @Test
    fun `our answer's duck lowers the fake player's actual volume`() {
        manager = buildManager()

        manager.duckEpisodeVolume()
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertEquals(LocalPlayer.VOLUME_DUCK, playerVolume, 0f)
        manager.restoreEpisodeVolume()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(LocalPlayer.VOLUME_NORMAL, playerVolume, 0f)
        assertTrue("the restore must not resume the episode", !player.resumed)
    }

    @Test
    fun `a third party's DUCK loss during our held answer never lifts our duck`() {
        manager = buildManager()

        manager.duckEpisodeVolume()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        manager.onFocusLoss(au.com.shiftyjelly.pocketcasts.preferences.model.PlayOverNotificationSetting.DUCK, transientLoss = true)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("both causes held: still ducked", LocalPlayer.VOLUME_DUCK, playerVolume, 0f)

        manager.onFocusGain(shouldResume = false)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("the focus gain releases only the third-party cause", LocalPlayer.VOLUME_DUCK, playerVolume, 0f)

        manager.restoreEpisodeVolume()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(LocalPlayer.VOLUME_NORMAL, playerVolume, 0f)
        // Stop the manager's background timers (started by the player-playing hook) so no
        // uncaught completion leaks into other tests in this JVM.
        managerScope.cancel()
    }

    @Test
    fun `our duck taken during a third party's DUCK loss outlasts the gain`() {
        manager = buildManager()

        manager.onFocusLoss(au.com.shiftyjelly.pocketcasts.preferences.model.PlayOverNotificationSetting.DUCK, transientLoss = true)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(LocalPlayer.VOLUME_DUCK, playerVolume, 0f)

        manager.duckEpisodeVolume()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        manager.onFocusGain(shouldResume = false)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("our answer's duck survives the third party's release", LocalPlayer.VOLUME_DUCK, playerVolume, 0f)

        manager.restoreEpisodeVolume()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(LocalPlayer.VOLUME_NORMAL, playerVolume, 0f)
        // Stop the manager's background timers (started by the player-playing hook) so no
        // uncaught completion leaks into other tests in this JVM.
        managerScope.cancel()
    }

    /** Robolectric's main thread name (e.g. "SDK 23 Main Thread @coroutine#N"): captured once so
     *  the thread assertions don't hard-code an SDK string. */
    private val mainThreadName = Thread.currentThread().name.removeSuffix("@coroutine#1").trim()

    /** A LOCAL player, through its own play path: load() -> handlePrepare -> playIfAllowed,
     *  which really runs the VOLUME_NORMAL reset. Everything else is stubbed at the handle*
     *  seams; isPlaying() is a real override so the reset path's state checks are honest. */
    private inner class FakeLocalPlayer(
        onPlayerEvent: (Player, PlayerEvent) -> Unit = { _, _ -> },
        startVolume: () -> Float = { LocalPlayer.VOLUME_NORMAL },
    ) : au.com.shiftyjelly.pocketcasts.repositories.playback.LocalPlayer(
        { player_, event ->
            if (event is au.com.shiftyjelly.pocketcasts.repositories.playback.PlayerEvent.PlayerPlaying) {
                localPlayingEvents.add(true)
            }
            onPlayerEvent(player_, event)
        },
        startVolume = startVolume,
    ) {
        var handlePlayVolume = LocalPlayer.VOLUME_NORMAL
        var handlePlayCalls = 0
        var handleVolume = LocalPlayer.VOLUME_NORMAL

        /** The thread of the last volume write: the player's own setVolume runs on its thread. */
        var volumeWriteThreadName: String? = null
        val playingEvents = localPlayingEvents
        override fun handlePrepare() {}
        override fun handleStop() {}
        override fun handlePause() {}
        override fun handlePlay() {
            handlePlayCalls++
            handlePlayVolume = handleVolume
        }
        override fun handleSeekToTimeMs(positionMs: Int) {}
        override fun handleIsBuffering() = false
        override fun handleIsPrepared() = true
        override fun handleCurrentPositionMs() = 0
        override suspend fun durationMs(): Int? = null
        override suspend fun bufferedUpToMs(): Int = 0
        override suspend fun bufferedPercentage(): Int = 0
        override fun supportsTrimSilence() = false
        override fun supportsVolumeBoost() = false
        override fun supportsVideo() = false
        override fun setPodcast(podcast: au.com.shiftyjelly.pocketcasts.models.entity.Podcast?) {}
        override fun setEpisode(episode: au.com.shiftyjelly.pocketcasts.models.entity.BaseEpisode, preferStream: Boolean) {}
        override val isRemote = false
        override suspend fun isPlaying() = playingEvents.isNotEmpty()
        override fun setVolume(volume: Float) {
            volumeWriteThreadName = Thread.currentThread().name
            handleVolume = volume
            playerVolume = volume
        }
    }

    /** A NEVER loss during our held answer pauses the episode; the reset is the arbiter's
     *  release (NORMAL only when no cause is held), so the duck holds and the pause holds. */
    @Test
    fun `a NEVER loss during our held answer pauses the episode and our restore neither lowers volume nor resumes`() {
        manager = buildManager()
        val playing = manager.playbackStateRelay.blockingFirst().copy(
            state = au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState.State.PLAYING,
        )
        manager.playbackStateRelay.accept(playing)
        manager.duckEpisodeVolume()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(LocalPlayer.VOLUME_DUCK, playerVolume, 0f)

        manager.onFocusLoss(au.com.shiftyjelly.pocketcasts.preferences.model.PlayOverNotificationSetting.NEVER, transientLoss = true)
        awaitPlayerPaused()
        assertTrue(
            "the episode must be paused by the NEVER loss",
            playerPaused,
        )
        assertEquals(
            "the NEVER pause must not lift the held answer's duck",
            LocalPlayer.VOLUME_DUCK,
            playerVolume,
            0f,
        )

        manager.restoreEpisodeVolume()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue("the answer's restore must not resume the episode", !player.resumed)
        assertEquals(LocalPlayer.VOLUME_NORMAL, playerVolume, 0f)
    }

    @Test
    fun `a NEVER loss then the focus gain while the answer is held resumes the episode still ducked`() {
        manager = buildManager()
        val playing = manager.playbackStateRelay.blockingFirst().copy(
            state = au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState.State.PLAYING,
        )
        manager.playbackStateRelay.accept(playing)
        manager.duckEpisodeVolume()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(LocalPlayer.VOLUME_DUCK, playerVolume, 0f)

        // The episode had been playing before the loss: a resume is only attempted then.
        manager.onFocusLoss(au.com.shiftyjelly.pocketcasts.preferences.model.PlayOverNotificationSetting.NEVER, transientLoss = true)
        awaitPlayerPaused()
        manager.onFocusGain(shouldResume = false)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(
            "the focus gain releases only the third-party cause; ours is still held",
            LocalPlayer.VOLUME_DUCK,
            playerVolume,
            0f,
        )

        // THE REAL RESUME THROUGH THE PRODUCTION WIRING: drop the installed player so the next
        // play is a genuine player SWITCH — the manager then builds its local player through the
        // injected PlayerFactory and plays through it. The play path's start volume is whatever
        // the manager passes to createSimplePlayer; a manager that drops that argument fails here.
        manager.player = null
        val resumeScope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default,
        )
        resumeScope.launch {
            try {
                manager.playQueueSuspend()
            } catch (t: Throwable) {
                backgroundLaunchFailure = t
                backgroundFailureStack = t.stackTraceToString()
            }
        }
        awaitCondition(timeoutMs = 10_000) {
            playerFactory.created?.let { it.handlePlayCalls > 0 } == true
        }
        val resumed = requireNotNull(playerFactory.created) {
            "the manager must create its local player through PlayerFactory; bgFailure=$backgroundLaunchFailure; calls=${playerFactory.createCalls}; stack=$backgroundFailureStack"
        }
        assertNull("the background play must not have thrown", backgroundLaunchFailure)
        assertEquals(
            "the manager must inject the arbiter's volume as the play path's start volume",
            LocalPlayer.VOLUME_DUCK,
            resumed.handlePlayVolume,
            0f,
        )
        assertEquals(
            "and the player stays at the arbiter's ducked volume after starting",
            LocalPlayer.VOLUME_DUCK,
            playerVolume,
            0f,
        )

        manager.restoreEpisodeVolume()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(LocalPlayer.VOLUME_NORMAL, playerVolume, 0f)
        // Stop the manager's background timers and the resume launch so no uncaught completion
        // leaks into other tests in this JVM.
        managerScope.cancel()
        resumeScope.cancel()
    }

    @Test
    fun `a third-party DUCK loss given up by a pause plays again at NORMAL`() {
        manager = buildManager()
        val playing = manager.playbackStateRelay.blockingFirst().copy(
            state = au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState.State.PLAYING,
        )
        manager.playbackStateRelay.accept(playing)

        // A third-party's DUCK loss puts its cause into the arbiter.
        manager.onFocusLoss(au.com.shiftyjelly.pocketcasts.preferences.model.PlayOverNotificationSetting.DUCK, transientLoss = true)
        shadowOf(android.os.Looper.getMainLooper()).idle()

        // Focus is then given UP by an outright pause: no GAIN callback will arrive, so the
        // cause must be released on the give-up path itself. Launched on Default — this thread
        // IS the Robolectric main thread, and pauseSuspend now hops to it for the release.
        manager.launch { manager.pauseSuspend() }
        awaitPlayerPaused()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        // The give-up release reaches the player's setVolume synchronously; a real player
        // refuses off-thread writes, so it must land on MAIN (red while the release ran on
        // the caller's dispatcher).
        assertTrue(
            "the pause's give-up release must write volume on the player's main thread; was: " +
                installedVolumeWriteThreadName,
            installedVolumeWriteThreadName!!.startsWith(mainThreadName),
        )

        // The next play must start at NORMAL: the arbiter must not be holding the stale cause.
        manager.player = null
        val resumeScope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default,
        )
        resumeScope.launch {
            try {
                manager.playQueueSuspend()
            } catch (t: Throwable) {
                backgroundLaunchFailure = t
                backgroundFailureStack = t.stackTraceToString()
            }
        }
        awaitCondition(timeoutMs = 10_000) {
            playerFactory.created?.let { it.handlePlayCalls > 0 } == true
        }
        val resumed = requireNotNull(playerFactory.created) {
            "the manager must create its local player through PlayerFactory; bgFailure=$backgroundLaunchFailure; calls=${playerFactory.createCalls}; stack=$backgroundFailureStack"
        }
        assertNull("the background play must not have thrown", backgroundLaunchFailure)
        assertEquals(
            "the stale third-party cause must not duck the next play's start volume",
            LocalPlayer.VOLUME_NORMAL,
            resumed.handlePlayVolume,
            0f,
        )
        // The arbiter's release reaches the player's setVolume synchronously, and a real player
        // refuses off-thread writes: the write must have run on MAIN, the player's own thread.
        assertTrue(
            "the resumed play's volume write must run on the player's main thread; was: " +
                resumed.volumeWriteThreadName,
            resumed.volumeWriteThreadName!!.startsWith(mainThreadName),
        )
        // Stop the manager's background timers and the resume launch so no uncaught completion
        // leaks into other tests in this JVM.
        managerScope.cancel()
        resumeScope.cancel()
    }

    @Test
    fun `an ALWAYS-setting loss during our held answer leaves the episode ducked and playing`() {
        manager = buildManager(au.com.shiftyjelly.pocketcasts.preferences.model.PlayOverNotificationSetting.ALWAYS)
        val playing = manager.playbackStateRelay.blockingFirst().copy(
            state = au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState.State.PLAYING,
        )
        manager.playbackStateRelay.accept(playing)
        manager.duckEpisodeVolume()
        shadowOf(android.os.Looper.getMainLooper()).idle()

        manager.onFocusLoss(au.com.shiftyjelly.pocketcasts.preferences.model.PlayOverNotificationSetting.ALWAYS, transientLoss = true)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(
            "the non-DUCK loss must not lift the held answer's duck",
            LocalPlayer.VOLUME_DUCK,
            playerVolume,
            0f,
        )
        assertTrue("nothing paused the episode", !playerPaused)
    }
}
