package au.com.shiftyjelly.pocketcasts.servers.cdn

interface StaticServiceManager {
    suspend fun getColors(podcastUuid: String): ArtworkColors?
}
