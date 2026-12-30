package au.com.shiftyjelly.pocketcasts.repositories.bookmark

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.models.entity.Bookmark
import au.com.shiftyjelly.pocketcasts.models.entity.PodcastEpisode
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.UserSetting
import au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackManager
import java.util.Date
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Headphone "Add bookmark" works for every account: bookmarks are part of the
 * always-granted entitlement, no subscription is consulted and no smart
 * enrichment call is made.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class BookmarkHelperTest {
    private val context: Context = ApplicationProvider.getApplicationContext<Application>()
    private val playbackManager = mock<PlaybackManager>()
    private val bookmarkManager = mock<BookmarkManager>()
    private val settings = mock<Settings>()
    private val episode = PodcastEpisode(uuid = "episode-1", podcastUuid = "podcast-1", publishedDate = Date())

    @Before
    fun setUp() {
        com.google.firebase.FirebaseApp.initializeApp(context)
    }

    @Test
    fun `adding a bookmark from headphones adds it without checking the subscription`() = runTest {
        val soundSetting = mock<UserSetting<Boolean>>()
        whenever(soundSetting.value) doReturn false
        whenever(settings.headphoneControlsPlayBookmarkConfirmationSound) doReturn soundSetting
        whenever(playbackManager.getCurrentEpisode()) doReturn episode
        whenever(playbackManager.getCurrentTimeMs(episode)) doReturn 42_000
        whenever(bookmarkManager.findByEpisodeTime(episode, 42)) doReturn null
        val bookmark = Bookmark(
            uuid = "bookmark-1",
            episodeUuid = episode.uuid,
            podcastUuid = "podcast-1",
            timeSecs = 42,
        )
        whenever(
            bookmarkManager.add(any(), any(), any(), any(), any(), anyOrNull(), anyOrNull(), anyOrNull()),
        ) doReturn bookmark

        BookmarkHelper(playbackManager, bookmarkManager, settings).handleAddBookmarkAction(context, isAndroidAutoConnected = true)

        verify(bookmarkManager).add(
            episode = any(),
            timeSecs = any(),
            title = any(),
            creationSource = any(),
            addedAt = any(),
            passage = anyOrNull(),
            passageLocation = anyOrNull(),
            referenceTime = anyOrNull(),
        )
        verify(settings, never()).cachedSubscription
        verify(bookmarkManager, never()).enrichBookmark(any(), any())
        verify(bookmarkManager, never()).enrichBookmarkPassage(any(), any())
    }
}
