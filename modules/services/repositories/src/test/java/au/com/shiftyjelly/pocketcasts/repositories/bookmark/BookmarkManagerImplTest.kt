package au.com.shiftyjelly.pocketcasts.repositories.bookmark

import au.com.shiftyjelly.pocketcasts.analytics.testing.TestEventSink
import au.com.shiftyjelly.pocketcasts.models.db.AppDatabase
import au.com.shiftyjelly.pocketcasts.models.db.dao.BookmarkDao
import au.com.shiftyjelly.pocketcasts.models.entity.Bookmark
import au.com.shiftyjelly.pocketcasts.repositories.sync.SyncManager
import com.automattic.eventhorizon.BookmarkEnrichmentTriggerType
import com.automattic.eventhorizon.EventHorizon
import com.automattic.eventhorizon.SourceViewType
import com.automattic.eventhorizon.Trackable
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions

/**
 * Smart bookmark enrichment and title generation call Pocket Casts' transcript
 * and enrich APIs: hard off in code, whatever the flags say.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BookmarkManagerImplTest {
    private val bookmarkDao = mock<BookmarkDao>()
    private val appDatabase = mock<AppDatabase> {
        on { bookmarkDao() } doReturn bookmarkDao
    }
    private val syncManager = mock<SyncManager>()
    private val events = mutableListOf<Trackable>()
    private val analytics = BookmarkGenerationAnalytics(EventHorizon { events += it })
    private val manager = BookmarkManagerImpl(
        appDatabase = appDatabase,
        eventHorizon = EventHorizon(TestEventSink()),
        syncManager = syncManager,
        bookmarkGenerationAnalytics = analytics,
        // Unconfined: a reverted implementation that launches async work on
        // the manager's own scope runs it immediately instead of escaping the
        // assertion below.
        defaultDispatcher = UnconfinedTestDispatcher(),
    )

    @Test
    fun `enriching a bookmark is a hard off`() = runTest {
        val bookmark = Bookmark(uuid = "bookmark-1", episodeUuid = "episode-1", podcastUuid = "podcast-1", timeSecs = 0)

        manager.enrichBookmark(bookmark, SourceViewType.Player)
        manager.enrichBookmarkPassage(bookmark, useFallbackTitle = true)

        verifyNoInteractions(syncManager, bookmarkDao)
    }

    @Test
    fun `suggesting a bookmark is a hard off`() = runTest {
        assertNull(manager.suggestBookmark("episode-1", 42))
        verifyNoInteractions(syncManager, bookmarkDao)
    }

    @Test
    fun `title generation is a hard off`() = runTest {
        val generation = manager.suggestTitle("a passage")

        assertNull(generation.title)
        assertEquals(TitleGeneration.HARD_OFF_REASON, generation.failureReason)
        verifyNoInteractions(syncManager, bookmarkDao)
    }

    @Test
    fun `a hard off title generation records no failure event`() = runTest {
        // The edit sheet reports whatever the manager returns; a hard-off call was never made, so
        // the analytics step must record nothing for it.
        analytics.report(
            generation = manager.suggestTitle("a passage"),
            episodeUuid = "episode-1",
            podcastUuid = null,
            trigger = BookmarkEnrichmentTriggerType.EditSheet,
            source = SourceViewType.Player,
        )

        assertTrue("a hard-off generation must not be reported", events.isEmpty())
    }
}
