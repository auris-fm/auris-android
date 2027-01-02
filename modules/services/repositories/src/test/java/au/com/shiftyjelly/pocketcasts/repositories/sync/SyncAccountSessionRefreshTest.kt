package au.com.shiftyjelly.pocketcasts.repositories.sync

import android.accounts.Account
import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.RefreshToken
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.repositories.notification.NotificationManager
import au.com.shiftyjelly.pocketcasts.servers.sync.SyncServiceManager
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisAccount
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisSession
import au.com.shiftyjelly.pocketcasts.servers.sync.exception.RefreshTokenExpiredException
import com.automattic.eventhorizon.EventHorizon
import com.squareup.moshi.Moshi
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mock
import org.mockito.junit.MockitoJUnitRunner
import org.mockito.kotlin.any
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * The session belongs to the Auris account service (docs/specs/accounts.md#tokens):
 * refresh goes to `POST /api/v1/account/refresh` and nowhere else, and the rotated refresh token the
 * answer carries is the one stored, because a replayed old token revokes the whole chain.
 */
@RunWith(MockitoJUnitRunner::class)
class SyncAccountSessionRefreshTest {
    @Mock private lateinit var settings: Settings

    @Mock private lateinit var syncAccountManager: SyncAccountManager

    @Mock private lateinit var syncServiceManager: SyncServiceManager

    @Mock private lateinit var moshi: Moshi

    @Mock private lateinit var notificationManager: NotificationManager

    @Mock private lateinit var context: android.content.Context

    private lateinit var syncManager: SyncManagerImpl
    private val account = Account("person@example.com", "au.com.shiftyjelly.pocketcasts")

    // The real refresher over the mocked store and service: the wiring under test is the
    // refresher's, not a stub of it. Lazy: the mocks exist only once the runner has set them.
    private val refresher: AurisSessionRefresher by lazy {
        AurisSessionRefresher(syncAccountManager, syncServiceManager, NoTermsFeeding)
    }

    @Before
    fun setUp() {
        whenever(syncAccountManager.getAccount()).thenReturn(account)
        syncManager = SyncManagerImpl(
            eventHorizon = EventHorizon(au.com.shiftyjelly.pocketcasts.analytics.testing.TestEventSink()),
            context = context,
            settings = settings,
            syncAccountManager = syncAccountManager,
            syncServiceManager = syncServiceManager,
            sessionRefresher = refresher,
            termsAcceptanceGate = NoTermsFeeding,
            termsOutdated = MutableTermsReading(),
            termsHoldActionSignal = TermsHoldActionSignal(),
            moshi = moshi,
            notificationManager = notificationManager,
        )
    }

    private fun session(access: String, refresh: String) = AurisSession(
        accessToken = AccessToken(access),
        refreshToken = RefreshToken(refresh),
        expiresIn = 900,
        account = AurisAccount(id = "6f1a3f8e-1c56-4f3d-9d6f-30e1b0f0f5b1", email = "person@example.com"),
    )

    @Test
    fun `an expired access token is refreshed through the account route, not the legacy token route`() = runTest {
        whenever(syncAccountManager.peekAccessToken(account)).thenReturn(null)
        whenever(syncAccountManager.getRefreshToken(account)).thenReturn(RefreshToken("refresh-old"))
        whenever(syncServiceManager.aurisRefresh(any())).thenReturn(session("access-new", "refresh-new"))

        val token = syncManager.getAccessToken(account)

        assertEquals("access-new", token.value)
        verify(syncServiceManager).aurisRefresh(any())
        verify(syncServiceManager, never()).loginToken(any())
    }

    @Test
    fun `the rotated refresh token is the one stored`() = runTest {
        whenever(syncAccountManager.peekAccessToken(account)).thenReturn(null)
        whenever(syncAccountManager.getRefreshToken(account)).thenReturn(RefreshToken("refresh-old"))
        whenever(syncServiceManager.aurisRefresh(any())).thenReturn(session("access-new", "refresh-new"))

        syncManager.getAccessToken(account)

        verify(syncAccountManager).setRefreshToken(RefreshToken("refresh-new"))
        verify(syncAccountManager).setAccessToken(AccessToken("access-new"))
    }

    @Test
    fun `a held access token is used without any exchange`() = runTest {
        whenever(syncAccountManager.peekAccessToken(account)).thenReturn(AccessToken("access-held"))

        val token = syncManager.getAccessToken(account)

        assertEquals("access-held", token.value)
        verify(syncServiceManager, never()).aurisRefresh(any())
        verify(syncServiceManager, never()).loginToken(any())
    }

    @Test
    fun `a 401 from refresh means the session is gone`() = runTest {
        whenever(syncAccountManager.peekAccessToken(account)).thenReturn(null)
        whenever(syncAccountManager.getRefreshToken(account)).thenReturn(RefreshToken("refresh-old"))
        whenever(syncServiceManager.aurisRefresh(any())).thenThrow(
            retrofit2.HttpException(
                retrofit2.Response.error<Any>(
                    401,
                    errorBody("""{"error":"invalid_token"}"""),
                ),
            ),
        )

        val outcome = runCatching { syncManager.getAccessToken(account) }
        assertTrue(
            "a refusal on the refresh route is the one thing that ends the session",
            outcome.exceptionOrNull() is RefreshTokenExpiredException,
        )
        verify(syncAccountManager).invalidateSessionIfCurrent(RefreshToken("refresh-old"))
    }

    @Test
    fun `a rate limit or outage is not a refusal`() = runTest {
        whenever(syncAccountManager.peekAccessToken(account)).thenReturn(null)
        whenever(syncAccountManager.getRefreshToken(account)).thenReturn(RefreshToken("refresh-old"))
        whenever(syncServiceManager.aurisRefresh(any())).thenThrow(
            retrofit2.HttpException(
                retrofit2.Response.error<Any>(
                    429,
                    errorBody("""{"error":"slow_down"}"""),
                ),
            ),
        )

        val outcome = runCatching { syncManager.getAccessToken(account) }
        // A 429 says "ask again later": the HttpException surfaces, and the session's tokens stand.
        assertTrue(outcome.exceptionOrNull() is retrofit2.HttpException)
        verify(syncAccountManager, never()).invalidateSessionIfCurrent(any())
    }

    private fun errorBody(body: String) = body.toResponseBody("application/json".toMediaType())
}
