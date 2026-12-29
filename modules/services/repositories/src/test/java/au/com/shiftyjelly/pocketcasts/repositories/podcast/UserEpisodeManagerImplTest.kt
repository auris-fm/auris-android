package au.com.shiftyjelly.pocketcasts.repositories.podcast

import au.com.shiftyjelly.pocketcasts.analytics.testing.TestEventSink
import au.com.shiftyjelly.pocketcasts.models.db.AppDatabase
import au.com.shiftyjelly.pocketcasts.models.db.dao.UserEpisodeDao
import au.com.shiftyjelly.pocketcasts.models.entity.ChapterIndices
import au.com.shiftyjelly.pocketcasts.models.entity.UserEpisode
import au.com.shiftyjelly.pocketcasts.models.type.EpisodePlayingStatus
import au.com.shiftyjelly.pocketcasts.models.type.UserEpisodeServerStatus
import au.com.shiftyjelly.pocketcasts.repositories.sync.SyncManager
import au.com.shiftyjelly.pocketcasts.servers.sync.ServerFile
import au.com.shiftyjelly.pocketcasts.sharedtest.MainCoroutineRule
import com.automattic.eventhorizon.EventHorizon
import java.util.Date
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mock
import org.mockito.junit.MockitoJUnitRunner
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(MockitoJUnitRunner::class)
class UserEpisodeManagerImplTest {
    @get:Rule
    val coroutineRule = MainCoroutineRule()

    @Mock
    lateinit var appDatabase: AppDatabase

    @Mock
    lateinit var userEpisodeDao: UserEpisodeDao

    @Mock
    lateinit var syncManager: SyncManager

    private lateinit var userEpisodeManagerImpl: UserEpisodeManagerImpl

    @Before
    fun setUp() = runTest {
        whenever(appDatabase.userEpisodeDao()).thenReturn(userEpisodeDao)
        userEpisodeManagerImpl = UserEpisodeManagerImpl(
            appDatabase = appDatabase,
            settings = mock(),
            downloadQueue = mock(),
        )
    }

    @Test
    fun `select chapter removes element`() = runTest {
        val userEpisode = UserEpisode(
            uuid = "uuid",
            publishedDate = Date(),
            deselectedChapters = ChapterIndices(listOf(1, 2, 3)),
        )

        userEpisodeManagerImpl.selectChapterIndexForEpisode(1, userEpisode)

        assertEquals(ChapterIndices(listOf(2, 3)), userEpisode.deselectedChapters)
    }

    @Test
    fun `deselect chapter adds element`() = runTest {
        val userEpisode = UserEpisode(
            uuid = "uuid",
            publishedDate = Date(),
            deselectedChapters = ChapterIndices(listOf(1, 2)),
        )

        userEpisodeManagerImpl.deselectChapterIndexForEpisode(3, userEpisode)

        assertEquals(ChapterIndices(listOf(1, 2, 3)), userEpisode.deselectedChapters)
    }

    @Test
    fun `deselect chapter is not added twice`() = runTest {
        val userEpisode = UserEpisode(
            uuid = "uuid",
            publishedDate = Date(),
            deselectedChapters = ChapterIndices(listOf(1, 2, 3)),
        )

        userEpisodeManagerImpl.deselectChapterIndexForEpisode(3, userEpisode)

        assertEquals(ChapterIndices(listOf(1, 2, 3)), userEpisode.deselectedChapters)
    }

    private fun serverFile(uuid: String, title: String) = ServerFile(
        uuid = uuid,
        colour = 0,
        contentType = "audio/mp3",
        duration = 100,
        hasCustomImage = false,
        imageUrl = "imageUrl",
        playedUpTo = 0,
        playedUpToModified = 0,
        playingStatus = EpisodePlayingStatus.NOT_PLAYED,
        playingStatusModified = 0,
        publishedDate = Date(),
        size = 1000,
        title = title,
    )
}
