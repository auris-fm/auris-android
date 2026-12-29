package au.com.shiftyjelly.pocketcasts.repositories.podcast

import au.com.shiftyjelly.pocketcasts.analytics.SourceView
import au.com.shiftyjelly.pocketcasts.models.db.AppDatabase
import au.com.shiftyjelly.pocketcasts.models.entity.ChapterIndices
import au.com.shiftyjelly.pocketcasts.models.entity.UserEpisode
import au.com.shiftyjelly.pocketcasts.models.type.EpisodeDownloadStatus
import au.com.shiftyjelly.pocketcasts.models.type.EpisodePlayingStatus
import au.com.shiftyjelly.pocketcasts.models.type.UserEpisodeServerStatus
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.repositories.download.DownloadQueue
import au.com.shiftyjelly.pocketcasts.repositories.download.DownloadType
import au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackManager
import au.com.shiftyjelly.pocketcasts.utils.log.LogBuffer
import java.util.Date
import javax.inject.Inject
import kotlin.coroutines.CoroutineContext
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import timber.log.Timber

interface UserEpisodeManager {
    suspend fun add(episode: UserEpisode, playbackManager: PlaybackManager)
    suspend fun update(episode: UserEpisode)
    suspend fun delete(episode: UserEpisode, playbackManager: PlaybackManager) = deleteAll(listOf(episode), playbackManager)
    suspend fun deleteAll(episodes: List<UserEpisode>, playbackManager: PlaybackManager)
    suspend fun findUserEpisodes(): List<UserEpisode>
    fun episodeFlow(uuid: String): Flow<UserEpisode?>
    suspend fun findEpisodeByUuid(uuid: String): UserEpisode?
    suspend fun findEpisodesByUuids(episodeUuids: List<String>): List<UserEpisode>
    suspend fun updateDownloadedFilePath(episode: UserEpisode, filePath: String)
    suspend fun updateFileType(episode: UserEpisode, fileType: String)
    suspend fun updateSizeInBytes(episode: UserEpisode, sizeInBytes: Long)
    suspend fun updateLastDownloadDate(episode: UserEpisode, date: Date)
    suspend fun updateEpisodeStatus(episode: UserEpisode, status: EpisodeDownloadStatus)
    suspend fun updateDownloadErrorDetails(episode: UserEpisode, errorDetails: String?)
    suspend fun updateDownloadTaskId(episode: UserEpisode, taskId: String?)
    fun userEpisodesSortedFlow(sortOrder: Settings.CloudSortOrder): Flow<List<UserEpisode>>
    suspend fun deletePlayedEpisodeIfReq(episode: UserEpisode, playbackManager: PlaybackManager)
    suspend fun markAsPlayed(episode: UserEpisode, playbackManager: PlaybackManager)
    suspend fun markAllAsPlayed(episodes: List<UserEpisode>, playbackManager: PlaybackManager)
    suspend fun markAllAsUnplayed(episodes: List<UserEpisode>)

    suspend fun selectChapterIndexForEpisode(chapterIndex: Int, episode: UserEpisode)
    suspend fun deselectChapterIndexForEpisode(chapterIndex: Int, episode: UserEpisode)
}

class UserEpisodeManagerImpl @Inject constructor(
    appDatabase: AppDatabase,
    val settings: Settings,
    val downloadQueue: DownloadQueue,
) : UserEpisodeManager,
    CoroutineScope {
    override val coroutineContext: CoroutineContext
        get() = Dispatchers.IO

    private val userEpisodeDao = appDatabase.userEpisodeDao()

    override suspend fun add(episode: UserEpisode, playbackManager: PlaybackManager) {
        userEpisodeDao.insert(episode)

        if (settings.cloudAddToUpNext.value) {
            playbackManager.playLast(episode = episode, source = SourceView.FILES)
        }
    }

    override suspend fun update(episode: UserEpisode) {
        userEpisodeDao.update(episode)
    }

    override suspend fun deleteAll(episodes: List<UserEpisode>, playbackManager: PlaybackManager) {
        episodes.forEach { episode ->
            playbackManager.removeEpisode(episodeToRemove = episode, source = SourceView.FILES, userInitiated = false)
        }
        val uuids = episodes.map(UserEpisode::uuid)
        downloadQueue.cancelAll(uuids, SourceView.FILES).join()
        userEpisodeDao.deleteAll(episodes)
    }

    override suspend fun findUserEpisodes(): List<UserEpisode> {
        return userEpisodeDao.findUserEpisodesDesc()
    }

    override fun userEpisodesSortedFlow(sortOrder: Settings.CloudSortOrder): Flow<List<UserEpisode>> {
        return when (sortOrder) {
            Settings.CloudSortOrder.NEWEST_OLDEST -> userEpisodeDao.findUserEpisodesDescFlow()
            Settings.CloudSortOrder.OLDEST_NEWEST -> userEpisodeDao.findUserEpisodesAscFlow()
            Settings.CloudSortOrder.A_TO_Z -> userEpisodeDao.findUserEpisodesTitleAscFlow()
            Settings.CloudSortOrder.Z_TO_A -> userEpisodeDao.findUserEpisodesTitleDescFlow()
            Settings.CloudSortOrder.SHORT_LONG -> userEpisodeDao.findUserEpisodesDurationAscFlow()
            Settings.CloudSortOrder.LONG_SHORT -> userEpisodeDao.findUserEpisodesDurationDescFlow()
        }.map { it.filterNot { episode -> episode.serverStatus == UserEpisodeServerStatus.MISSING } }
    }

    override fun episodeFlow(uuid: String): Flow<UserEpisode?> {
        return userEpisodeDao.findEpisodeFlow(uuid)
    }

    override suspend fun findEpisodeByUuid(uuid: String): UserEpisode? {
        return userEpisodeDao.findEpisodeByUuid(uuid)
    }

    override suspend fun findEpisodesByUuids(episodeUuids: List<String>): List<UserEpisode> {
        return userEpisodeDao.findEpisodesByUuids(episodeUuids)
    }

    override suspend fun updateEpisodeStatus(episode: UserEpisode, status: EpisodeDownloadStatus) {
        userEpisodeDao.updateEpisodeStatusBlocking(episode.uuid, status)
    }

    override suspend fun updateDownloadedFilePath(episode: UserEpisode, filePath: String) {
        userEpisodeDao.updateDownloadedFilePath(episode.uuid, filePath)
    }

    override suspend fun updateFileType(episode: UserEpisode, fileType: String) {
        userEpisodeDao.updateFileType(episode.uuid, fileType)
    }

    override suspend fun updateSizeInBytes(episode: UserEpisode, sizeInBytes: Long) {
        userEpisodeDao.updateSizeInBytes(episode.uuid, sizeInBytes)
    }

    override suspend fun updateLastDownloadDate(episode: UserEpisode, date: Date) {
        userEpisodeDao.updateDownloadedAttemptDate(episode.uuid, date)
    }

    override suspend fun updateDownloadErrorDetails(episode: UserEpisode, errorDetails: String?) {
        userEpisodeDao.updateDownloadError(episode.uuid, errorDetails)
    }

    override suspend fun updateDownloadTaskId(episode: UserEpisode, taskId: String?) {
        userEpisodeDao.updateDownloadTaskId(episode.uuid, taskId)
    }

    override suspend fun deletePlayedEpisodeIfReq(episode: UserEpisode, playbackManager: PlaybackManager) {
        if (settings.deleteLocalFileAfterPlaying.value) {
            downloadQueue.cancel(episode.uuid, SourceView.PLAYER).join()

            if (episode.serverStatus == UserEpisodeServerStatus.LOCAL) {
                userEpisodeDao.delete(episode)
            }
        }
    }

    override suspend fun markAsPlayed(episode: UserEpisode, playbackManager: PlaybackManager) {
        playbackManager.removeEpisode(episode, source = SourceView.UNKNOWN, userInitiated = false)
        deletePlayedEpisodeIfReq(episode, playbackManager)
    }

    override suspend fun markAllAsPlayed(episodes: List<UserEpisode>, playbackManager: PlaybackManager) {
        episodes.map { it.uuid }.chunked(500).forEach { userEpisodeDao.updateAllPlayingStatus(it, System.currentTimeMillis(), EpisodePlayingStatus.COMPLETED) }
        episodes.forEach {
            markAsPlayed(it, playbackManager)
        }
    }

    override suspend fun markAllAsUnplayed(episodes: List<UserEpisode>) {
        episodes.map { it.uuid }.chunked(500).forEach { userEpisodeDao.markAllUnplayed(it, System.currentTimeMillis()) }
    }

    override suspend fun selectChapterIndexForEpisode(chapterIndex: Int, episode: UserEpisode) {
        val deselectedChapterIndices = episode.deselectedChapters
        if (!deselectedChapterIndices.contains(chapterIndex)) return
        episode.deselectedChapters = ChapterIndices(deselectedChapterIndices - chapterIndex)
        userEpisodeDao.update(episode)
    }

    override suspend fun deselectChapterIndexForEpisode(chapterIndex: Int, episode: UserEpisode) {
        val deselectedChapterIndices = episode.deselectedChapters
        if (deselectedChapterIndices.contains(chapterIndex)) return
        episode.deselectedChapters = ChapterIndices(deselectedChapterIndices + chapterIndex)
        userEpisodeDao.update(episode)
    }
}
