package au.com.shiftyjelly.pocketcasts.repositories.playback

import android.content.Context
import au.com.shiftyjelly.pocketcasts.analytics.SourceView
import au.com.shiftyjelly.pocketcasts.models.entity.BaseEpisode
import au.com.shiftyjelly.pocketcasts.models.entity.PodcastEpisode
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.repositories.podcast.AlternateEnclosureManager
import au.com.shiftyjelly.pocketcasts.repositories.podcast.EpisodeManager
import au.com.shiftyjelly.pocketcasts.repositories.podcast.PodcastManager
import au.com.shiftyjelly.pocketcasts.repositories.user.StatsManager
import com.automattic.android.tracks.crashlogging.CrashLogging
import com.automattic.eventhorizon.EventHorizon
import dagger.Lazy
import java.util.Date
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/**
 * THE STEP-7 CONTRACT AT THE MANAGER: the chosen episode ends up CURRENT, PAUSED,
 * at the TOP of the queue — whatever the queue already holds (e.g. a queue synced
 * from another device at step 6) — and the rest of the queue keeps its order. An
 * episode already in the queue moves to the top instead of appearing twice.
 */
@RunWith(RobolectricTestRunner::class)
class PlaybackManagerLoadEpisodePausedAtTopTest {

    private lateinit var manager: PlaybackManager
    private lateinit var fakeQueue: FakeUpNextQueue
    private lateinit var fakePlayer: FakePausePlayer

    private val chosen = PodcastEpisode(uuid = "chosen", publishedDate = Date())
    private val queuedA = PodcastEpisode(uuid = "queued-a", publishedDate = Date())
    private val queuedB = PodcastEpisode(uuid = "queued-b", publishedDate = Date())

    /** Order-tracking fake mirroring the REAL UpNextQueueImpl position rules
     *  (UpNextQueueImpl.saveChangesBlocking): the PlayNow action inserts at POSITION 0
     *  and becomes current; PlayNext inserts at POSITION 1, behind the current
     *  episode. An episode already in the queue is not duplicated. */
    private inner class FakeUpNextQueue : UpNextQueue {
        val episodes = mutableListOf<PodcastEpisode>()
        var playedNow: PodcastEpisode? = null
        var playedNextAtOne: PodcastEpisode? = null

        override val isEmpty: Boolean get() = episodes.isEmpty()
        override val currentEpisode: BaseEpisode? get() = episodes.firstOrNull()
        override val queueEpisodes: List<BaseEpisode> get() = episodes

        override suspend fun playNow(episode: BaseEpisode, automaticUpNextSource: au.com.shiftyjelly.pocketcasts.preferences.model.AutoPlaySource?, isUserInitiated: Boolean, onAdd: (() -> Unit)?) {
            episodes.removeAll { it.uuid == episode.uuid }
            episodes.add(0, episode as PodcastEpisode)
            playedNow = episode
            onAdd?.invoke()
        }
        override suspend fun playNextBlocking(episode: BaseEpisode, isUserInitiated: Boolean, onAdd: (() -> Unit)?) {
            episodes.removeAll { it.uuid == episode.uuid }
            if (episodes.isEmpty()) episodes.add(episode as PodcastEpisode) else episodes.add(1, episode as PodcastEpisode)
            playedNextAtOne = episode
            onAdd?.invoke()
        }

        override suspend fun playLast(episode: BaseEpisode, isUserInitiated: Boolean, onAdd: (() -> Unit)?) = error("not expected")
        override suspend fun playAllNext(episodes: List<BaseEpisode>, isUserInitiated: Boolean) = error("not expected")
        override suspend fun playAllLast(episodes: List<BaseEpisode>, isUserInitiated: Boolean) = error("not expected")
        override suspend fun removeEpisode(episode: BaseEpisode, shouldShuffleUpNext: Boolean) = error("not expected")
        override suspend fun clearAndPlayAll(episodes: List<BaseEpisode>, isUserInitiated: Boolean) = error("not expected")
        override fun moveEpisode(from: Int, to: Int) = error("not expected")
        override fun changeList(episodes: List<BaseEpisode>) {
            this.episodes.clear()
            this.episodes.addAll(episodes.map { it as PodcastEpisode })
        }
        override fun clearUpNext() = error("not expected")
        override fun removeAll() = error("not expected")
        override suspend fun removeAllIncludingChanges() = error("not expected")
        override suspend fun importServerChangesBlocking(episodes: List<BaseEpisode>, playbackManager: PlaybackManager) = error("not expected")
        override fun contains(uuid: String): Boolean = episodes.any { it.uuid == uuid }
        override fun isCurrentEpisode(episode: BaseEpisode): Boolean = currentEpisode?.uuid == episode.uuid
        override val changesObservable: io.reactivex.Observable<UpNextQueue.State> = io.reactivex.Observable.never()
        override val changesFlow: kotlinx.coroutines.flow.Flow<UpNextQueue.State> = kotlinx.coroutines.flow.emptyFlow()
        override val size: Int get() = episodes.size

        override fun setupBlocking() {}
        override fun updateCurrentEpisodeState(state: UpNextQueue.State) {}
        override fun sortUpNext(sortType: au.com.shiftyjelly.pocketcasts.models.type.UpNextSortType) {}
    }

    /** Records whether playback ever STARTED — loading paused must never play. */
    private inner class FakePausePlayer : Player {
        var started = false
        var loadedEpisode: BaseEpisode? = null
        override val isRemote = false
        override val isStreaming = false
        override val filePath: String? = null
        override val url: String? = null
        override val episodeUuid: String? = null
        override val name = "fake-pause"
        override val isDownloading = false
        override val onPlayerEvent: (Player, PlayerEvent) -> Unit = { _, _ -> }
        override suspend fun load(currentPositionMs: Int) { loadedEpisode = null }
        override suspend fun getCurrentPositionMs() = 0
        override suspend fun play(currentPositionMs: Int) { started = true }
        override suspend fun pause() {}
        override suspend fun stop() {}
        override suspend fun setPlaybackEffects(playbackEffects: au.com.shiftyjelly.pocketcasts.models.to.PlaybackEffects) {}
        override suspend fun seekToTimeMs(positionMs: Int) {}
        override suspend fun isPlaying() = started
        override suspend fun isBuffering() = false
        override suspend fun durationMs(): Int? = null
        override suspend fun bufferedUpToMs() = 0
        override suspend fun bufferedPercentage() = 0
        override fun supportsTrimSilence() = false
        override fun supportsVolumeBoost() = false
        override fun supportsVideo() = false
        override fun setPodcast(podcast: au.com.shiftyjelly.pocketcasts.models.entity.Podcast?) {}
        override fun setEpisode(episode: BaseEpisode, preferStream: Boolean) { loadedEpisode = episode }
        override fun setVolume(volume: Float) {}
    }

    @Before
    fun setUp() = runBlocking {
        fakeQueue = FakeUpNextQueue()
        fakePlayer = FakePausePlayer()
        manager = buildManager(fakeQueue)
        manager.player = fakePlayer
    }

    /** The manager hops to Dispatchers.Main inside loadCurrentEpisode: run the call off
     *  the test thread and idle the looper, exactly like the duck-volume test. */
    private fun loadChosenPaused() {
        val scope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        scope.launch { manager.loadEpisodePausedAtTop(chosen, source = SourceView.ONBOARDING_RECOMMENDATIONS) }
        val deadline = System.currentTimeMillis() + 10_000
        while (fakePlayer.loadedEpisode?.uuid != "chosen" && System.currentTimeMillis() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(25)
        }
        shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    @Test
    fun `with an existing queue - the episode is current on top paused and the rest keeps its order`() {
        fakeQueue.changeList(listOf(queuedA, queuedB))

        loadChosenPaused()

        assertEquals(listOf("chosen", "queued-a", "queued-b"), fakeQueue.episodes.map { it.uuid })
        assertEquals("chosen", fakeQueue.currentEpisode?.uuid)
        assertEquals("chosen", fakePlayer.loadedEpisode?.uuid)
        assertTrue("loading paused must never start playback", !fakePlayer.started)
    }

    @Test
    fun `an episode already in the queue moves to the top and does not appear twice`() {
        fakeQueue.changeList(listOf(queuedA, chosen, queuedB))

        loadChosenPaused()

        assertEquals(listOf("chosen", "queued-a", "queued-b"), fakeQueue.episodes.map { it.uuid })
        assertEquals("chosen", fakePlayer.loadedEpisode?.uuid)
        assertTrue("loading paused must never start playback", !fakePlayer.started)
    }

    @Test
    fun `the manager uses the PlayNow action - never PlayNext`() {
        fakeQueue.changeList(listOf(queuedA, queuedB))

        loadChosenPaused()

        // PlayNext inserts at POSITION 1 in UpNextQueueImpl, which would leave the old
        // current episode current. Only the PlayNow action gives the step-7 contract.
        assertEquals("chosen", fakeQueue.playedNow?.uuid)
        assertEquals(null, fakeQueue.playedNextAtOne)
    }

    private fun buildManager(queue: UpNextQueue): PlaybackManager {
        val context: Context = RuntimeEnvironment.getApplication()
        val playOverNotificationSetting: au.com.shiftyjelly.pocketcasts.preferences.UserSetting<au.com.shiftyjelly.pocketcasts.preferences.model.PlayOverNotificationSetting> = mock {
            on { value } doReturn au.com.shiftyjelly.pocketcasts.preferences.model.PlayOverNotificationSetting.NEVER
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
        val episodeManager: EpisodeManager = mock()
        runBlocking {
            whenever(episodeManager.findByUuid(chosen.uuid)).thenReturn(chosen)
            whenever(episodeManager.findByUuid(queuedA.uuid)).thenReturn(queuedA)
            whenever(episodeManager.findByUuid(queuedB.uuid)).thenReturn(queuedB)
        }
        val alternateEnclosureManager: AlternateEnclosureManager = mock {
            on { findForEpisode(chosen.uuid) } doReturn emptyList<au.com.shiftyjelly.pocketcasts.models.entity.EpisodeAlternateEnclosure>()
            on { findForEpisode(queuedA.uuid) } doReturn emptyList<au.com.shiftyjelly.pocketcasts.models.entity.EpisodeAlternateEnclosure>()
            on { findForEpisode(queuedB.uuid) } doReturn emptyList<au.com.shiftyjelly.pocketcasts.models.entity.EpisodeAlternateEnclosure>()
        }
        val castManager: au.com.shiftyjelly.pocketcasts.repositories.chromecast.CastManager = mock()
        org.mockito.kotlin.whenever { castManager.isConnected() }.doReturn(false)
        return PlaybackManager(
            settings = settings,
            podcastManager = mock(),
            episodeManager = episodeManager,
            statsManager = mock<StatsManager>(),
            playerManager = object : PlayerFactory {
                override fun createCastPlayer(onPlayerEvent: (Player, PlayerEvent) -> Unit): Player = error("cast player not expected")
                override fun createSimplePlayer(
                    onPlayerEvent: (Player, PlayerEvent) -> Unit,
                    startVolume: () -> Float,
                ): Player = fakePlayer
            },
            castManager = castManager,
            application = context,
            playlistManager = mock(),
            downloadQueue = mock(),
            upNextQueue = queue,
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
            generatedChapterSeeker = mock<Lazy<au.com.shiftyjelly.pocketcasts.repositories.fingerprint.GeneratedChapterSeeker>>(),
            playbackServiceErrorReporter = mock(),
        )
    }

}
