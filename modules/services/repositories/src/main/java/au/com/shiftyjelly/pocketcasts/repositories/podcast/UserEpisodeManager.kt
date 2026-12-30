package au.com.shiftyjelly.pocketcasts.repositories.podcast

import android.content.Context
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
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
import au.com.shiftyjelly.pocketcasts.repositories.download.task.UploadEpisodeTask
import au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackManager
import au.com.shiftyjelly.pocketcasts.repositories.sync.SyncManager
import au.com.shiftyjelly.pocketcasts.servers.sync.FileAccount
import au.com.shiftyjelly.pocketcasts.servers.sync.FilePost
import au.com.shiftyjelly.pocketcasts.servers.sync.FileUploadData
import au.com.shiftyjelly.pocketcasts.servers.sync.ServerFile
import au.com.shiftyjelly.pocketcasts.utils.Optional
import au.com.shiftyjelly.pocketcasts.utils.log.LogBuffer
import com.automattic.eventhorizon.EpisodeUploadFailedEvent
import com.automattic.eventhorizon.EpisodeUploadFinishedEvent
import com.automattic.eventhorizon.EventHorizon
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.net.HttpURLConnection
import java.util.Date
import java.util.UUID
import javax.inject.Inject
import kotlin.coroutines.CoroutineContext
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import retrofit2.HttpException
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
    fun uploadToServer(userEpisode: UserEpisode, waitForWifi: Boolean)
    suspend fun performUploadToServer(userEpisode: UserEpisode, playbackManager: PlaybackManager)
    fun removeFromCloud(userEpisode: UserEpisode)
    fun cancelUpload(userEpisode: UserEpisode)
    suspend fun syncFiles(playbackManager: PlaybackManager)
    fun getPlaybackUrl(userEpisode: UserEpisode): String
    suspend fun getSignedPlaybackUrl(userEpisode: UserEpisode): String
    suspend fun updateDownloadedFilePath(episode: UserEpisode, filePath: String)
    suspend fun updateFileType(episode: UserEpisode, fileType: String)
    suspend fun updateSizeInBytes(episode: UserEpisode, sizeInBytes: Long)
    suspend fun updateLastDownloadDate(episode: UserEpisode, date: Date)
    suspend fun updateEpisodeStatus(episode: UserEpisode, status: EpisodeDownloadStatus)
    suspend fun updateDownloadErrorDetails(episode: UserEpisode, errorDetails: String?)
    suspend fun updateDownloadTaskId(episode: UserEpisode, taskId: String?)
    fun accountUsageFlow(): Flow<Optional<FileAccount>>
    fun userEpisodesSortedFlow(sortOrder: Settings.CloudSortOrder): Flow<List<UserEpisode>>
    suspend fun deletePlayedEpisodeIfReq(episode: UserEpisode, playbackManager: PlaybackManager)
    fun autoUploadToCloudIfReq(episode: UserEpisode)
    suspend fun downloadMissingUserEpisode(uuid: String, placeholderTitle: String?, placeholderPublished: Date?): UserEpisode?
    fun syncFilesInBackground(playbackManager: PlaybackManager)
    suspend fun uploadImageToServer(userEpisode: UserEpisode, imageFile: File)
    suspend fun updateFiles(files: List<UserEpisode>)
    suspend fun deleteImageFromServer(userEpisode: UserEpisode)
    fun monitorUploads(context: Context)
    suspend fun removeCloudStatusFromFiles(playbackManager: PlaybackManager)
    suspend fun markAsPlayed(episode: UserEpisode, playbackManager: PlaybackManager)
    suspend fun markAllAsPlayed(episodes: List<UserEpisode>, playbackManager: PlaybackManager)
    suspend fun markAllAsUnplayed(episodes: List<UserEpisode>)

    suspend fun selectChapterIndexForEpisode(chapterIndex: Int, episode: UserEpisode)
    suspend fun deselectChapterIndexForEpisode(chapterIndex: Int, episode: UserEpisode)
}

object UploadProgressManager {
    private val uploadProgress = MutableStateFlow(mapOf<String, Float>())

    internal fun pushProgress(episodeUuid: String, progress: Float) {
        uploadProgress.update { it + (episodeUuid to progress) }
    }

    fun progressFlow(episodeUuid: String): Flow<Float> {
        return uploadProgress.mapNotNull { it[episodeUuid] }
    }

    fun clearProgress(episodeUuid: String) {
        uploadProgress.update { it - episodeUuid }
    }
}

private const val WORK_MANAGER_UPLOAD_TASK = "uploadTask"

class UserEpisodeManagerImpl @Inject constructor(
    appDatabase: AppDatabase,
    val syncManager: SyncManager,
    val settings: Settings,
    val downloadQueue: DownloadQueue,
    @ApplicationContext val context: Context,
    val eventHorizon: EventHorizon,
) : UserEpisodeManager,
    CoroutineScope {
    override val coroutineContext: CoroutineContext
        get() = Dispatchers.IO

    // Null until the first usage load; Optional has identity equality so every write still re-emits
    private val usageState = MutableStateFlow<Optional<FileAccount>?>(null)
    private val userEpisodeDao = appDatabase.userEpisodeDao()
    private val upNextDao = appDatabase.upNextDao()

    override fun monitorUploads(context: Context) {
        WorkManager.getInstance(context).getWorkInfosByTagLiveData(WORK_MANAGER_UPLOAD_TASK)
            .observeForever { tasks ->
                launch {
                    tasks.forEach { task ->
                        userEpisodeDao.findByUploadTaskId(task.id.toString())?.let { userEpisode ->
                            when (task.state) {
                                WorkInfo.State.BLOCKED -> {
                                    userEpisodeDao.updateServerStatus(userEpisode.uuid, UserEpisodeServerStatus.WAITING_FOR_WIFI)
                                }

                                WorkInfo.State.SUCCEEDED -> {
                                    userEpisodeDao.updateServerStatus(userEpisode.uuid, UserEpisodeServerStatus.UPLOADED)
                                    userEpisodeDao.updateUploadTaskId(userEpisode.uuid, null)
                                }

                                WorkInfo.State.FAILED -> {
                                    userEpisodeDao.updateServerStatus(userEpisode.uuid, UserEpisodeServerStatus.LOCAL)
                                    userEpisodeDao.updateUploadError(userEpisode.uuid, task.outputData.getString(UploadEpisodeTask.OUTPUT_ERROR_MESSAGE))
                                    userEpisodeDao.updateUploadTaskId(userEpisode.uuid, null)
                                }

                                WorkInfo.State.RUNNING -> {
                                    userEpisodeDao.updateServerStatus(userEpisode.uuid, UserEpisodeServerStatus.UPLOADING)
                                }

                                WorkInfo.State.CANCELLED -> {
                                    userEpisodeDao.updateServerStatus(userEpisode.uuid, UserEpisodeServerStatus.LOCAL)
                                    userEpisodeDao.updateUploadTaskId(userEpisode.uuid, null)
                                }

                                WorkInfo.State.ENQUEUED -> {
                                    userEpisodeDao.updateServerStatus(userEpisode.uuid, UserEpisodeServerStatus.QUEUED)
                                }
                            }
                        }
                    }
                }
            }
    }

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
            cancelUpload(episode)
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

    override suspend fun downloadMissingUserEpisode(uuid: String, placeholderTitle: String?, placeholderPublished: Date?): UserEpisode? = withContext(Dispatchers.IO) {
        // Cloud files are Pocket Casts account storage: fetching one from the
        // server is a hard off in code, whatever the settings say.
        userEpisodeDao.findEpisodeByUuid(uuid)
    }

    override fun syncFilesInBackground(playbackManager: PlaybackManager) = Unit

    override suspend fun updateFiles(files: List<UserEpisode>) = Unit

    override suspend fun syncFiles(playbackManager: PlaybackManager) = Unit

    override fun uploadToServer(userEpisode: UserEpisode, waitForWifi: Boolean) {
        // Cloud files are Pocket Casts account storage: uploading is a hard
        // off in code, whatever the settings or subscription say.
        return
    }

    override suspend fun performUploadToServer(userEpisode: UserEpisode, playbackManager: PlaybackManager) {
        // Cloud files are Pocket Casts account storage: uploading is a hard
        // off in code, whatever the settings say.
    }

    override suspend fun uploadImageToServer(userEpisode: UserEpisode, imageFile: File) = Unit

    override fun cancelUpload(userEpisode: UserEpisode) = Unit

    override fun removeFromCloud(userEpisode: UserEpisode) {
        // Cloud files are Pocket Casts account storage: deleting on the server
        // is a hard off in code, whatever the settings say.
    }

    override suspend fun deleteImageFromServer(userEpisode: UserEpisode) = Unit

    override fun getPlaybackUrl(userEpisode: UserEpisode) = syncManager.getPlaybackUrl(userEpisode)

    override suspend fun getSignedPlaybackUrl(userEpisode: UserEpisode) = syncManager.getSignedPlaybackUrl(userEpisode)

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

    override fun accountUsageFlow(): Flow<Optional<FileAccount>> {
        return usageState.filterNotNull()
    }

    override suspend fun deletePlayedEpisodeIfReq(episode: UserEpisode, playbackManager: PlaybackManager) {
        if (settings.deleteLocalFileAfterPlaying.value) {
            downloadQueue.cancel(episode.uuid, SourceView.PLAYER).join()

            if (episode.serverStatus == UserEpisodeServerStatus.LOCAL) {
                userEpisodeDao.delete(episode)
            }
        }
    }

    override fun autoUploadToCloudIfReq(episode: UserEpisode) {
        // Cloud files are Pocket Casts account storage and the account service
        // grants none: auto-upload is a hard off in code, whatever the settings
        // or subscription say.
    }

    override suspend fun removeCloudStatusFromFiles(playbackManager: PlaybackManager) = withContext(Dispatchers.IO) {
        userEpisodeDao.findUserEpisodesDesc().forEach {
            if (!it.isDownloaded) { // Cloud only
                delete(it, playbackManager)
            } else if (it.isDownloaded && it.serverStatus == UserEpisodeServerStatus.UPLOADED) {
                userEpisodeDao.updateServerStatus(it.uuid, UserEpisodeServerStatus.LOCAL)
            }
        }

        // Cancel all uploads
        WorkManager.getInstance(context).cancelAllWorkByTag(WORK_MANAGER_UPLOAD_TASK)

        // Clear usage
        usageState.value = Optional.empty()

        return@withContext // Need this to satisfy the type for implicit return (which is dumb)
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

fun UserEpisode.toServerPostFile(): FilePost {
    return FilePost(
        uuid = this.uuid,
        title = this.title,
        colour = this.tintColorIndex,
        playedUpTo = this.playedUpTo.roundToInt(),
        playingStatus = this.playingStatus.ordinal + 1,
        duration = this.duration.roundToInt(),
        hasCustomImage = this.hasCustomImage,
    )
}

private fun List<UserEpisode>.toServerPost(): List<FilePost> = this.map { it.toServerPostFile() }

fun UserEpisode.toUploadData(): FileUploadData {
    return FileUploadData(
        uuid = this.uuid,
        title = this.title,
        colour = this.tintColorIndex,
        duration = this.duration.roundToInt(),
        contentType = fileType ?: "audio/mp3",
    )
}

fun ServerFile.toUserEpisode(): UserEpisode {
    return UserEpisode(
        uuid = this.uuid,
        fileType = this.contentType,
        duration = this.duration.toDouble(),
        artworkUrl = this.imageUrl,
        playedUpTo = this.playedUpTo.toDouble(),
        playedUpToModified = this.playedUpToModified,
        playingStatus = this.playingStatus,
        playingStatusModified = this.playingStatusModified,
        publishedDate = this.publishedDate,
        sizeInBytes = this.size,
        title = this.title,
        serverStatus = UserEpisodeServerStatus.UPLOADED,
        hasCustomImage = this.hasCustomImage,
        tintColorIndex = this.colour,
        addedDate = this.publishedDate,
    )
}
