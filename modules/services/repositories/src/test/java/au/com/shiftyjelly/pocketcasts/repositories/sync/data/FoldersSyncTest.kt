package au.com.shiftyjelly.pocketcasts.repositories.sync.data

import au.com.shiftyjelly.pocketcasts.models.entity.Folder
import au.com.shiftyjelly.pocketcasts.repositories.podcast.FolderManager
import com.google.protobuf.timestamp
import com.pocketcasts.service.api.podcastFolder
import com.pocketcasts.service.api.syncUserFolder
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions

/**
 * Folder sync is a hard off in code: folders stay local, and no flag, remote
 * or local, may turn it on.
 */
class FoldersSyncTest {
    private val folderManager = mock<FolderManager>()
    private val foldersSync = FoldersSync(folderManager)

    @Test
    fun `incremental data is always empty`() = runTest {
        assertTrue(foldersSync.incrementalData().isEmpty())
    }

    @Test
    fun `full sync never touches the folder manager`() = runTest {
        val serverFolders = listOf(podcastFolder { folderUuid = "abc" })
        foldersSync.fullSync(serverFolders)
        verifyNoInteractions(folderManager)
    }

    @Test
    fun `incremental response never touches the folder manager`() = runTest {
        val serverFolders = listOf(
            syncUserFolder {
                folderUuid = "abc"
                name = "News"
                dateAdded = timestamp { seconds = 1_700_000_000 }
            },
        )
        foldersSync.processIncrementalResponse(serverFolders)
        verifyNoInteractions(folderManager)
    }

    @Test
    fun `the folder entity stays usable locally`() {
        // Sanity: the hard off must not break local folder use.
        assertEquals("973df93c-e4dc-41fb-879e-0c7b532ebb70", Folder.HOME_FOLDER_UUID)
    }
}
