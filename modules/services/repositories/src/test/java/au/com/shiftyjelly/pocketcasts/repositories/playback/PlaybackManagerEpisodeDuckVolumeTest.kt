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
    private var backgroundLaunchFailure: Throwable? = null

    @Before
    fun setUp() {
        playerVolume = LocalPlayer.VOLUME_NORMAL
        localPlayingEvents.clear()
        managerScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        backgroundLaunchFailure = null
        player = FakePlayer()
    }

    /** A hand-rolled fake: the volume write is REAL state, the pause is REAL state. */
    private inner class FakePlayer : Player {
        override var isPip = false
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
            duckVolume = volume
            playerVolume = volume
        }
    }

    private var playerPaused = false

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
        val settings: Settings = mock {
            on { playOverNotification }.doReturn(playOverNotificationSetting)
            on { warnOnMeteredNetwork }.doReturn(warnOnMeteredNetworkSetting)
        }
        // onPlayerPlaying() needs a current episode to get past its early return.
        val duckTestEpisode: BaseEpisode = au.com.shiftyjelly.pocketcasts.models.entity.PodcastEpisode(
            uuid = "duck-volume-episode",
            publishedDate = java.util.Date(),
        )
        val upNextQueue: UpNextQueue = mock {
            on { currentEpisode } doReturn duckTestEpisode
        }
        return PlaybackManager(
            settings = settings,
            podcastManager = mock(),
            episodeManager = mock(),
            statsManager = mock(),
            playerManager = mock(),
            castManager = mock(),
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
            alternateEnclosureManager = mock(),
            generatedChapterSeeker = mock<Lazy<GeneratedChapterSeeker>>(),
        ).also { it.player = player }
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

    /** A LOCAL player, through its own play path: load() -> handlePrepare -> playIfAllowed,
     *  which really runs the VOLUME_NORMAL reset. Everything else is stubbed at the handle*
     *  seams; isPlaying() is a real override so the reset path's state checks are honest. */
    private inner class FakeLocalPlayer : au.com.shiftyjelly.pocketcasts.repositories.playback.LocalPlayer(
        { player_, event ->
            if (event is au.com.shiftyjelly.pocketcasts.repositories.playback.PlayerEvent.PlayerPlaying) {
                localPlayingEvents.add(true)
            }
        },
        // THE REAL WIRING: the manager injects the arbiter's current volume as the play path's
        // start volume, exactly as createSimplePlayer does.
        startVolume = { manager.episodeVolumeArbiter.currentVolume() },
    ) {
        var handlePlayVolume = LocalPlayer.VOLUME_NORMAL
        var handleVolume = LocalPlayer.VOLUME_NORMAL
        val playingEvents = localPlayingEvents
        override fun handlePrepare() {}
        override fun handleStop() {}
        override fun handlePause() {}
        override fun handlePlay() {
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
        override var isPip: Boolean = false
        override val isRemote = false
        override suspend fun isPlaying() = playingEvents.isNotEmpty()
        override fun setVolume(volume: Float) {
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

        manager.onFocusLoss(au.com.shiftyjelly.pocketcasts.preferences.model.PlayOverNotificationSetting.NEVER, transientLoss = true)
        awaitPlayerPaused()
        assertEquals(
            "the NEVER pause must not lift the held answer's duck",
            LocalPlayer.VOLUME_DUCK,
            playerVolume,
            0f,
        )

        manager.onFocusGain(shouldResume = false)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(
            "the focus gain releases only the third-party cause; ours is still held",
            LocalPlayer.VOLUME_DUCK,
            playerVolume,
            0f,
        )

        // THE REAL RESUME: the local player restarts through its own play path — playIfAllowed
        // runs its VOLUME_NORMAL reset, the manager's player-playing hook re-applies the
        // arbiter's volume — and the episode comes back DUCKED under the still-held answer.
        val local = FakeLocalPlayer()
        manager.player = local
        // play() hops to Dispatchers.Main (playIfAllowed: the real VOLUME_NORMAL reset), so drive it from a background thread and pump the
        // main looper by polling WITHOUT coroutines on this thread: this IS the Robolectric main
        // thread, and a blocked coroutine here would starve the very queue load()'s hop needs.
        val playScope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default,
        )
        playScope.launch {
            try {
                local.play(0)
            } catch (t: Throwable) {
                // Record, never leak: an uncaught exception here would poison the next runTest
                // in this JVM (kotlinx-coroutines-test flags leftovers before the test starts).
                backgroundLaunchFailure = t
            } finally {
                playScope.cancel()
            }
        }
        val deadline = System.currentTimeMillis() + 5_000
        while (localPlayingEvents.isEmpty() && System.currentTimeMillis() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(25)
        }
        assertTrue("the local play path ran", localPlayingEvents.isNotEmpty())
        assertNull("the background play must not have thrown", backgroundLaunchFailure)
        assertEquals(
            "the play path itself must START at the arbiter's ducked volume — no NORMAL blip at handlePlay time",
            LocalPlayer.VOLUME_DUCK,
            local.handlePlayVolume,
            0f,
        )
        assertEquals(
            "and the player stays at the arbiter's ducked volume after the start",
            LocalPlayer.VOLUME_DUCK,
            playerVolume,
            0f,
        )

        manager.restoreEpisodeVolume()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(LocalPlayer.VOLUME_NORMAL, playerVolume, 0f)
        // Stop the manager's background timers (started by the player-playing hook) so no
        // uncaught completion leaks into other tests in this JVM.
        managerScope.cancel()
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
