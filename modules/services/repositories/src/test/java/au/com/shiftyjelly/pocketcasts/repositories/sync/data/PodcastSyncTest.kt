package au.com.shiftyjelly.pocketcasts.repositories.sync.data

import au.com.shiftyjelly.pocketcasts.models.entity.Podcast
import au.com.shiftyjelly.pocketcasts.repositories.podcast.PodcastManager
import com.google.protobuf.boolValue
import com.google.protobuf.stringValue
import com.pocketcasts.service.api.SyncUserPodcast
import com.pocketcasts.service.api.folderUuidOrNull
import com.pocketcasts.service.api.syncUserPodcast
import com.pocketcasts.service.api.userPodcastResponse
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * Folders stay local: the sync never uploads a folder id for a podcast and
 * never takes the server's folder assignment.
 */
class PodcastSyncTest {
    private val podcastManager = mock<PodcastManager>()
    private val podcastSync = PodcastSync(podcastManager, Semaphore(1))

    @Test
    fun `incremental record never carries a folder uuid`() = runTest {
        val podcast = Podcast(uuid = "podcast-1", isSubscribed = true).apply {
            folderUuid = "folder-1"
        }
        whenever(podcastManager.findPodcastsToSync()).thenReturn(listOf(podcast))

        val records = podcastSync.incrementalData()

        assertEquals(1, records.size)
        assertFalse(records.single().podcast.carriesFolderUuid())
    }

    @Test
    fun `incremental response never applies the server folder assignment`() = runTest {
        val local = Podcast(uuid = "podcast-1", isSubscribed = true).apply {
            folderUuid = null
        }
        whenever(podcastManager.findPodcastByUuid("podcast-1")).thenReturn(local)
        val serverPodcast = syncUserPodcast {
            uuid = "podcast-1"
            subscribed = boolValue { value = true }
            folderUuid = stringValue { value = "server-folder" }
        }

        podcastSync.processIncrementalResponse(listOf(serverPodcast))

        val captor = argumentCaptor<Podcast>()
        verify(podcastManager).updatePodcast(captor.capture())
        assertEquals(null, captor.firstValue.folderUuid)
    }

    @Test
    fun `full sync never applies the server folder assignment`() = runTest {
        val local = Podcast(uuid = "podcast-1", isSubscribed = true).apply {
            folderUuid = null
        }
        whenever(podcastManager.findSubscribedNoOrder()).thenReturn(listOf(local))
        val serverPodcast = userPodcastResponse {
            uuid = "podcast-1"
            folderUuid = stringValue { value = "server-folder" }
        }

        podcastSync.fullSync(listOf(serverPodcast))

        assertEquals(null, local.folderUuid)
        verify(podcastManager).updatePodcast(local)
    }

    @Test
    fun `folder uuid is dropped from the incremental record even when the podcast has one`() = runTest {
        val podcast = Podcast(uuid = "podcast-2", isSubscribed = true).apply {
            folderUuid = "folder-2"
        }
        whenever(podcastManager.findPodcastsToSync()).thenReturn(listOf(podcast))

        val record = podcastSync.incrementalData().single().podcast

        assertEquals("podcast-2", record.uuid)
        assertFalse(record.carriesFolderUuid())
    }

    private fun SyncUserPodcast.carriesFolderUuid() = folderUuidOrNull != null
}
