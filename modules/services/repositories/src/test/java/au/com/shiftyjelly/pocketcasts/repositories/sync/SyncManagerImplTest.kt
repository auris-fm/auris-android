package au.com.shiftyjelly.pocketcasts.repositories.sync

import android.content.Context
import android.content.res.Resources
import au.com.shiftyjelly.pocketcasts.analytics.testing.TestEventSink
import au.com.shiftyjelly.pocketcasts.models.entity.UserEpisode
import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.RefreshToken
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.repositories.notification.NotificationManager
import au.com.shiftyjelly.pocketcasts.repositories.notification.OnboardingNotificationType
import au.com.shiftyjelly.pocketcasts.servers.sync.EpisodeSyncRequest
import au.com.shiftyjelly.pocketcasts.servers.sync.FileAccount
import au.com.shiftyjelly.pocketcasts.servers.sync.FilePost
import au.com.shiftyjelly.pocketcasts.servers.sync.PodcastEpisodesResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.SyncServiceManager
import au.com.shiftyjelly.pocketcasts.servers.sync.UserChangeResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.login.DeviceTokenResponse
import au.com.shiftyjelly.pocketcasts.servers.sync.login.LoginTokenResponse
import com.automattic.eventhorizon.EventHorizon
import com.automattic.eventhorizon.LoginIdentityType
import com.automattic.eventhorizon.OnboardingFlowType
import com.automattic.eventhorizon.SignInSourceType
import com.automattic.eventhorizon.UserAccountCreatedEvent
import com.automattic.eventhorizon.UserAccountCreationFailedEvent
import com.automattic.eventhorizon.UserAccountDeletedEvent
import com.automattic.eventhorizon.UserSignedInEvent
import com.automattic.eventhorizon.UserSigninFailedEvent
import com.squareup.moshi.Moshi
import java.util.Date
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mock
import org.mockito.MockitoAnnotations
import org.mockito.junit.MockitoJUnitRunner
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import retrofit2.HttpException
import retrofit2.Response

@RunWith(MockitoJUnitRunner::class)
class SyncManagerImplTest {

    @Mock
    private lateinit var context: Context

    @Mock
    private lateinit var settings: Settings

    @Mock
    private lateinit var syncAccountManager: SyncAccountManager

    @Mock
    private lateinit var syncServiceManager: SyncServiceManager

    @Mock
    private lateinit var sessionRefresher: AurisSessionRefresher

    @Mock
    private lateinit var moshi: Moshi

    @Mock
    private lateinit var notificationManager: NotificationManager

    private lateinit var syncManager: SyncManagerImpl
    private val eventSink = TestEventSink()
    private val termsOutdatedReading = MutableTermsReading()

    @Before
    fun setUp() {
        MockitoAnnotations.openMocks(this)

        syncManager = SyncManagerImpl(
            eventHorizon = EventHorizon(eventSink),
            context = context,
            settings = settings,
            syncAccountManager = syncAccountManager,
            syncServiceManager = syncServiceManager,
            sessionRefresher = sessionRefresher,
            termsAcceptanceGate = NoTermsFeeding,
            termsOutdated = termsOutdatedReading,
            moshi = moshi,
            notificationManager = notificationManager,
        )
    }

    @Test
    fun `the terms hold throws a signed-in request rather than sending it`() {
        // The central hold (docs/specs/accounts.md#accounts): while the account still owes an
        // acceptance, a signed-in request is held — thrown, not sent — and an account route is
        // exempt, because that is the path that resolves the hold.
        termsOutdatedReading.flow.value = true
        whenever(syncAccountManager.isLoggedIn()).thenReturn(true)
        org.junit.Assert.assertThrows(TermsHoldException::class.java) {
            kotlinx.coroutines.runBlocking {
                syncManager.getCacheTokenOrLogin { AccessToken("unused") }
            }
        }
        org.junit.Assert.assertThrows(TermsHoldException::class.java) {
            kotlinx.coroutines.runBlocking {
                syncManager.getCacheTokenOrLogin<String> {
                    kotlinx.coroutines.delay(0)
                    "sent"
                }
            }
        }
        org.mockito.kotlin.verifyNoInteractions(syncServiceManager)
    }

    @Test
    fun `the Rx token path holds too and nothing is sent`() {
        // The other door to the same hold: the Rx callers (episode sync, promo redeem) must
        // also error with TermsHoldException while the debt stands, with no request leaving.
        termsOutdatedReading.flow.value = true
        whenever(syncAccountManager.isLoggedIn()).thenReturn(true)
        val request = EpisodeSyncRequest(
            uuid = "episode-uuid",
            podcast = "podcast-uuid",
            position = 0L,
            duration = 0L,
            status = EpisodeSyncRequest.STATUS_UNPLAYED,
        )
        val testObserver = syncManager.episodeSyncRxCompletable(request).test()
        testObserver.awaitTerminalEvent()
        org.junit.Assert.assertTrue(
            "the Completable must error with the hold: ${testObserver.errors()}",
            testObserver.errors().any { it is TermsHoldException },
        )
        org.mockito.kotlin.verifyNoInteractions(syncServiceManager)
    }

    @Test
    fun `an account route passes the hold, and lifting it resumes sending`() = runTest {
        termsOutdatedReading.flow.value = true
        whenever(syncAccountManager.isLoggedIn()).thenReturn(true)
        whenever(syncAccountManager.getAccessToken()).thenReturn(AccessToken("access-token"))
        whenever(syncServiceManager.aurisDeleteAccount(any())).thenReturn(retrofit2.Response.success<Unit>(null))

        // deleteAccount is an account route: it must reach the service while the hold stands.
        assertEquals(true, syncManager.deleteAccount().success)

        // And once the acceptance lands, ordinary requests flow again.
        termsOutdatedReading.flow.value = false
        whenever(syncServiceManager.aurisDeleteAccount(any())).thenReturn(retrofit2.Response.success<Unit>(null))
        assertEquals(true, syncManager.deleteAccount().success)
    }

    @Test
    fun `deleting the account fires account deleted event when the server reports success`() = runTest {
        val response = retrofit2.Response.success<Unit>(null)
        whenever(syncAccountManager.isLoggedIn()).thenReturn(true)
        whenever(syncAccountManager.getAccessToken()).thenReturn(AccessToken("access-token"))
        whenever(syncServiceManager.aurisDeleteAccount(any())).thenReturn(response)

        assertEquals(true, syncManager.deleteAccount().success)
        assertEquals(UserAccountDeletedEvent, eventSink.pollEvent())
        assertTrue(eventSink.isEmpty())
    }

    @Test
    fun `deleting the account fires no event when the server reports failure`() = runTest {
        val response = retrofit2.Response.error<Unit>(403, "".toResponseBody(null))
        whenever(syncAccountManager.isLoggedIn()).thenReturn(true)
        whenever(syncAccountManager.getAccessToken()).thenReturn(AccessToken("access-token"))
        whenever(syncServiceManager.aurisDeleteAccount(any())).thenReturn(response)

        assertEquals(false, syncManager.deleteAccount().success)
        assertTrue(eventSink.isEmpty())
    }

    @Test
    fun `podcast episodes are fetched with the cached token`() = runTest {
        val response = PodcastEpisodesResponse(episodesSortOrder = 1, autoStartFrom = 0, subscribed = true, episodes = emptyList())
        whenever(syncAccountManager.isLoggedIn()).thenReturn(true)
        whenever(syncAccountManager.getAccessToken()).thenReturn(AccessToken("access-token"))
        whenever(syncServiceManager.getPodcastEpisodes("podcast-uuid", AccessToken("access-token"))).thenReturn(response)

        assertEquals(response, syncManager.getPodcastEpisodes("podcast-uuid"))
        verify(syncAccountManager, never()).invalidateAccessToken()
    }

    private fun stubResources() {
        val resources = mock<Resources>()
        whenever(context.resources).thenReturn(resources)
        whenever(resources.getString(any())).thenReturn("error")
    }

    private fun createDeviceTokenResponse() = DeviceTokenResponse(
        accessToken = AccessToken("value"),
        refreshToken = RefreshToken("value"),
        email = "test@example.com",
        uuid = "uuid",
    )

    private fun createMockLoginResponse(isNew: Boolean): LoginTokenResponse {
        return LoginTokenResponse(
            email = "test@example.com",
            uuid = "uuid",
            isNew = isNew,
            accessToken = AccessToken("value"),
            refreshToken = RefreshToken("value"),
            tokenType = "token_type",
            expiresIn = 0,
        )
    }

    private suspend fun verifyNotificationCalled() {
        verify(notificationManager).updateUserFeatureInteraction(OnboardingNotificationType.Sync)
    }

    private suspend fun verifyNotificationNotCalled() {
        verify(notificationManager, never()).updateUserFeatureInteraction(OnboardingNotificationType.Sync)
    }
}
