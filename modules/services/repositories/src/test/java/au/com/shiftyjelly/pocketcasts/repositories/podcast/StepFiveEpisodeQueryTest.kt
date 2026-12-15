package au.com.shiftyjelly.pocketcasts.repositories.podcast

import android.content.Context
import androidx.room.Room
import au.com.shiftyjelly.pocketcasts.models.db.AppDatabase
import au.com.shiftyjelly.pocketcasts.models.di.addTypeConverters
import au.com.shiftyjelly.pocketcasts.models.entity.Podcast
import au.com.shiftyjelly.pocketcasts.models.entity.PodcastEpisode
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.repositories.download.DownloadQueue
import au.com.shiftyjelly.pocketcasts.repositories.podcast.UserEpisodeManager
import au.com.shiftyjelly.pocketcasts.servers.podcast.PodcastCacheServiceManager
import com.automattic.eventhorizon.EventHorizon
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The step-7 "chosen episode" query against a REAL in-memory database: it is the
 * newest episode of the podcasts picked at onboarding step 5 only. A synced
 * subscription the user did NOT pick must never be chosen, even with a newer
 * episode (spec ruling on item 6), and empty picks select nothing.
 */
@Config(manifest = Config.NONE)
@RunWith(RobolectricTestRunner::class)
class StepFiveEpisodeQueryTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        val context: Context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .addTypeConverters(au.com.shiftyjelly.pocketcasts.models.di.ModelModule.provideRoomConverters(com.squareup.moshi.Moshi.Builder().build()))
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun insertPodcast(uuid: String, subscribed: Boolean) = runBlocking {
        db.podcastDao().insertBlocking(Podcast(uuid = uuid, isSubscribed = subscribed))
    }

    private fun insertEpisode(uuid: String, podcastUuid: String, daysAgo: Long) = runBlocking {
        db.episodeDao().insertBlocking(
            PodcastEpisode(uuid = uuid, publishedDate = Date(System.currentTimeMillis() - daysAgo * 86_400_000L)),
        )
        // The episode's podcast link is the podcast_uuid column; set it directly
        // since PodcastEpisode carries it separately from the join key.
        db.openHelper.writableDatabase.execSQL(
            "UPDATE podcast_episodes SET podcast_id = '$podcastUuid' WHERE uuid = '$uuid'",
        )
    }

    /** Runs the query the way production does — through
     *  EpisodeManagerImpl.findEpisodesWhereBlocking, so the test cannot drift
     *  from the production SQL prefix (review round 2). */
    private fun query(queryAfterWhere: String?): List<PodcastEpisode> {
        val manager = EpisodeManagerImpl(
            settings = mock<Settings> {},
            downloadQueue = mock<DownloadQueue> {},
            context = RuntimeEnvironment.getApplication(),
            appDatabase = db,
            podcastCacheServiceManager = mock<PodcastCacheServiceManager> {},
            userEpisodeManager = mock<UserEpisodeManager> {},
            ioDispatcher = Dispatchers.Main,
            eventHorizon = mock<EventHorizon> {},
        )
        return runBlocking {
            manager.findEpisodesWhereBlocking(
                queryAfterWhere = queryAfterWhere ?: "",
                forSubscribedPodcastsOnly = true,
            )
        }
    }

    @Test
    fun `the newest episode of the picked podcasts wins`() {
        insertPodcast("picked-a", subscribed = true)
        insertPodcast("picked-b", subscribed = true)
        insertEpisode("old-pick", "picked-a", daysAgo = 10)
        insertEpisode("new-pick", "picked-b", daysAgo = 2)

        val result = query(StepFiveEpisodeQuery.chosenEpisodeQueryAfterWhere(listOf("picked-a", "picked-b")))

        assertEquals(listOf("new-pick"), result.map { it.uuid })
    }

    @Test
    fun `a newer episode of a synced subscription that was not picked loses`() {
        insertPodcast("picked", subscribed = true)
        insertPodcast("synced-not-picked", subscribed = true)
        insertEpisode("picked-episode", "picked", daysAgo = 10)
        insertEpisode("synced-newer", "synced-not-picked", daysAgo = 1)

        val result = query(StepFiveEpisodeQuery.chosenEpisodeQueryAfterWhere(listOf("picked")))

        assertEquals(listOf("picked-episode"), result.map { it.uuid })
    }

    @Test
    fun `empty picks select nothing`() {
        assertNull(StepFiveEpisodeQuery.chosenEpisodeQueryAfterWhere(emptyList()))
    }

    @Test
    fun `picked podcasts with no episodes in the database yet return nothing`() {
        insertPodcast("picked-empty", subscribed = true)
        insertPodcast("other", subscribed = true)
        insertEpisode("other-episode", "other", daysAgo = 1)

        val result = query(StepFiveEpisodeQuery.chosenEpisodeQueryAfterWhere(listOf("picked-empty")))

        assertTrue(result.isEmpty())
    }

    @Test
    fun `a pick that is no longer subscribed is excluded`() {
        insertPodcast("picked-unsubscribed", subscribed = false)
        insertEpisode("unsub-episode", "picked-unsubscribed", daysAgo = 1)

        val result = query(StepFiveEpisodeQuery.chosenEpisodeQueryAfterWhere(listOf("picked-unsubscribed")))

        assertTrue(result.isEmpty())
    }
}
