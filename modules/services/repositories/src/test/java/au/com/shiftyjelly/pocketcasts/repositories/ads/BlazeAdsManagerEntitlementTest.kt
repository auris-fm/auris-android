package au.com.shiftyjelly.pocketcasts.repositories.ads

import au.com.shiftyjelly.pocketcasts.servers.cdn.StaticServiceManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify

// Auris shows no ads: the manager must never fetch or emit one.
class BlazeAdsManagerEntitlementTest {

    private val staticServiceManager = mock<StaticServiceManager>()

    @Test
    fun `updateAds never fetches ads`() = runTest {
        BlazeAdsManagerImpl(staticServiceManager).updateAds()
        verify(staticServiceManager, never()).getBlazeAds()
    }

    @Test
    fun `no ad is ever shown, signed out or signed in`() = runTest {
        val manager = BlazeAdsManagerImpl(staticServiceManager)
        assertNull(manager.findPodcastListAd().first())
        assertNull(manager.findPlayerAd().first())
    }
}
