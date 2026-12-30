package au.com.shiftyjelly.pocketcasts.repositories.whatsnew

import android.content.Context
import au.com.shiftyjelly.pocketcasts.models.type.Subscription
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.UserSetting
import au.com.shiftyjelly.pocketcasts.repositories.sync.SyncManager
import au.com.shiftyjelly.pocketcasts.sharedtest.InMemoryFeatureFlagRule
import au.com.shiftyjelly.pocketcasts.utils.featureflag.Feature
import au.com.shiftyjelly.pocketcasts.utils.featureflag.FeatureFlag
import com.jakewharton.rxrelay2.BehaviorRelay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class WhatsNewManagerImplTest {
    @get:Rule
    val featureFlagRule = InMemoryFeatureFlagRule()

    private lateinit var readStateStore: WhatsNewReadStateStore
    private val syncManager = mock<SyncManager>()
    private lateinit var settings: Settings

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("whats-new-manager-test", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        readStateStore = WhatsNewReadStateStore(preferences)
        settings = mock()
        val subscription = mock<UserSetting<Subscription?>>()
        whenever(subscription.flow) doReturn kotlinx.coroutines.flow.MutableStateFlow(null)
        whenever(settings.cachedSubscription) doReturn subscription
        val showDot = mock<UserSetting<Boolean>>()
        whenever(showDot.flow) doReturn kotlinx.coroutines.flow.MutableStateFlow(true)
        whenever(settings.showWhatsNewDot) doReturn showDot
        whenever(settings.getVersion()) doReturn "8.22"
        whenever(syncManager.isLoggedInObservable) doReturn BehaviorRelay.createDefault(false)
    }

    private fun TestScope.manager() = WhatsNewManagerImpl(
        readStateStore = readStateStore,
        settings = settings,
        syncManager = syncManager,
        ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        applicationScope = backgroundScope,
    )

    @Test
    fun `the catalog is a hard off with the flag on`() = runTest {
        FeatureFlag.setEnabled(Feature.WHATS_NEW_FEED, true)
        val manager = manager()

        manager.refreshIfNeeded()
        manager.refresh()

        assertNull(manager.catalog.value)
    }

    @Test
    fun `the catalog is a hard off with the flag off`() = runTest {
        FeatureFlag.setEnabled(Feature.WHATS_NEW_FEED, false)
        val manager = manager()

        manager.refreshIfNeeded()
        manager.refresh()

        assertNull(manager.catalog.value)
    }

    @Test
    fun `the feed stays empty and never syncs read state to Pocket Casts`() = runTest {
        FeatureFlag.setEnabled(Feature.WHATS_NEW_FEED, true)
        val manager = manager()

        manager.refreshIfNeeded()
        manager.syncReadState()

        assertEquals(emptyList<Any>(), manager.feedMessages.first())
        org.mockito.kotlin.verify(syncManager, org.mockito.kotlin.never()).markWhatsNewAsRead(org.mockito.kotlin.any())
        org.mockito.kotlin.verify(syncManager, org.mockito.kotlin.never()).markWhatsNewAsUnread(org.mockito.kotlin.any())
        org.mockito.kotlin.verify(syncManager, org.mockito.kotlin.never()).getWhatsNewReadMessageIds(org.mockito.kotlin.any())
    }
}
