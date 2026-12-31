package au.com.shiftyjelly.pocketcasts.servers.cdn

import javax.inject.Inject

class StaticServiceManagerImpl @Inject constructor(
    private val service: StaticService,
) : StaticServiceManager {
    override suspend fun getColors(podcastUuid: String): ArtworkColors? {
        return service.getColors(podcastUuid)?.toArtworkColors()
    }
}
