package au.com.shiftyjelly.pocketcasts.repositories.ads

import au.com.shiftyjelly.pocketcasts.models.entity.BlazeAd
import au.com.shiftyjelly.pocketcasts.servers.cdn.StaticServiceManager
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

@Singleton
class BlazeAdsManagerImpl @Inject constructor(
    private val staticServiceManager: StaticServiceManager,
) : BlazeAdsManager {

    override suspend fun updateAds() {
        // Auris shows no ads: never fetch, whatever the membership.
    }

    override fun findPodcastListAd(): Flow<BlazeAd?> {
        return flowOf(null)
    }

    override fun findPlayerAd(): Flow<BlazeAd?> {
        return flowOf(null)
    }
}
