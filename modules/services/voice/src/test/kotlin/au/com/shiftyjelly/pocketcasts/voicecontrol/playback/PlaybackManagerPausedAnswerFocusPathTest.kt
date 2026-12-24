package au.com.shiftyjelly.pocketcasts.voicecontrol.playback

import android.content.Context
import au.com.shiftyjelly.pocketcasts.repositories.playback.LocalPlayer
import au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackManager
import au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState
import au.com.shiftyjelly.pocketcasts.repositories.playback.Player
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import au.com.shiftyjelly.pocketcasts.repositories.playback.PlayerEvent
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * THE OTHER NEVER ORDER, AT THE REAL MANAGER: the episode is ALREADY paused by a NEVER loss when
 * the answer starts. Admission is false (no focus held while the loss is outstanding), so the
 * answer takes the transient-focus path: no in-app cause is taken, nothing resumes, and the
 * restore retires only the focus request.
 */
@RunWith(RobolectricTestRunner::class)
class PlaybackManagerPausedAnswerFocusPathTest {

    private lateinit var manager: PlaybackManager
    private lateinit var player: FakePlayer
    private var playerVolume = LocalPlayer.VOLUME_NORMAL

    @Before
    fun setUp() {
        playerVolume = LocalPlayer.VOLUME_NORMAL
        player = FakePlayer()
    }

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
        val resumed = AtomicBoolean(false)
        val paused = AtomicBoolean(false)
        override suspend fun load(currentPositionMs: Int) {}
        override suspend fun getCurrentPositionMs() = 0
        override suspend fun play(currentPositionMs: Int) {
            resumed.set(true)
        }
        override suspend fun pause() {
            paused.set(true)
        }
        override suspend fun stop() {}
        override suspend fun setPlaybackEffects(playbackEffects: au.com.shiftyjelly.pocketcasts.models.to.PlaybackEffects) {}
        override suspend fun seekToTimeMs(positionMs: Int) {}
        override suspend fun isPlaying() = false
        override suspend fun isBuffering() = false
        override suspend fun durationMs(): Int? = null
        override suspend fun bufferedUpToMs() = 0
        override suspend fun bufferedPercentage() = 0
        override fun supportsTrimSilence() = false
        override fun supportsVolumeBoost() = false
        override fun supportsVideo() = false
        override fun setVolume(volume: Float) {
            duckVolume = volume
            playerVolume = volume
        }
        override fun setPodcast(podcast: au.com.shiftyjelly.pocketcasts.models.entity.Podcast?) {}
        override fun setEpisode(episode: au.com.shiftyjelly.pocketcasts.models.entity.BaseEpisode, preferStream: Boolean) {}
    }

    private val recordingPublication = RecordingRoutedOutputPublication()

    private class RecordingRoutedOutputPublication : au.com.shiftyjelly.pocketcasts.repositories.playback.RoutedOutputPublication {
        val published = mutableListOf<Int?>()
        override fun publish(routedType: Int?) {
            published.add(routedType)
        }
    }

    private fun buildManager(): PlaybackManager {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val playOverNotificationSetting: au.com.shiftyjelly.pocketcasts.preferences.UserSetting<au.com.shiftyjelly.pocketcasts.preferences.model.PlayOverNotificationSetting> = mock {
            on { value } doReturn au.com.shiftyjelly.pocketcasts.preferences.model.PlayOverNotificationSetting.NEVER
        }
        val settings: au.com.shiftyjelly.pocketcasts.preferences.Settings = mock {
            on { playOverNotification } doReturn playOverNotificationSetting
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
            upNextQueue = mock(),
            notificationHelper = mock(),
            userEpisodeManager = mock(),
            eventHorizon = mock<com.automattic.eventhorizon.EventHorizon>(),
            syncManager = mock(),
            bookmarkManager = mock(),
            showNotesManager = mock(),
            chapterManager = mock(),
            sleepTimer = mock(),
            playbackManagerNetworkWatcherFactory = mock(),
            applicationScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default),
            crashLogging = mock<com.automattic.android.tracks.crashlogging.CrashLogging>(),
            upNextHistoryManager = mock(),
            notificationManager = mock(),
            autoPlaySelector = mock(),
            browseTreeProvider = mock(),
            alternateEnclosureManager = mock(),
            generatedChapterSeeker = mock<dagger.Lazy<au.com.shiftyjelly.pocketcasts.repositories.fingerprint.GeneratedChapterSeeker>>(),
            playbackServiceErrorReporter = mock(),
            routedOutputPublication = java.util.Optional.of<au.com.shiftyjelly.pocketcasts.repositories.playback.RoutedOutputPublication>(recordingPublication),
            routedOutputQuery = org.mockito.kotlin.mock(),
            playbackConfigRegistrar = org.mockito.kotlin.mock(),
        ).also { it.player = player }
    }

    @Test
    fun `an answer started while a NEVER loss has paused the episode takes the focus path`() = runBlocking {
        manager = buildManager()
        val playing = manager.playbackStateRelay.blockingFirst().copy(state = PlaybackState.State.PLAYING)
        manager.playbackStateRelay.accept(playing)
        manager.onFocusLoss(au.com.shiftyjelly.pocketcasts.preferences.model.PlayOverNotificationSetting.NEVER, transientLoss = true)
        withTimeout(5_000) {
            while (!player.paused.get()) {
                kotlinx.coroutines.delay(25)
                shadowOf(android.os.Looper.getMainLooper()).idle()
            }
        }

        val context = org.robolectric.RuntimeEnvironment.getApplication() as Context
        val sink = PlaybackManagerPlaybackSink(manager, context)
        sink.duck()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(
            "no in-app cause is taken while the episode is paused without focus",
            LocalPlayer.VOLUME_NORMAL,
            playerVolume,
            0f,
        )
        sink.restore()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertFalse("nothing resumed the episode", player.resumed.get())
        assertEquals(LocalPlayer.VOLUME_NORMAL, playerVolume, 0f)
        assertTrue(player.paused.get())
    }
}
