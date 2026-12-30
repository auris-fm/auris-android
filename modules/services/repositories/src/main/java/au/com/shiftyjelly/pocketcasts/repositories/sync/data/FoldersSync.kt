package au.com.shiftyjelly.pocketcasts.repositories.sync.data

import au.com.shiftyjelly.pocketcasts.repositories.podcast.FolderManager
import com.pocketcasts.service.api.PodcastFolder
import com.pocketcasts.service.api.Record
import com.pocketcasts.service.api.SyncUserFolder

internal class FoldersSync(
    folderManager: FolderManager,
) {
    // Folders stay local: Android sync still points at Pocket Casts' servers
    // and the account service grants no folder storage. Every method here is a
    // hard off in code: no flag, remote or local, can turn folder sync on.

    suspend fun fullSync(serverFolders: List<PodcastFolder>) = Unit

    suspend fun incrementalData(): List<Record> = emptyList()

    suspend fun processIncrementalResponse(serverFolders: List<SyncUserFolder>) = Unit
}
