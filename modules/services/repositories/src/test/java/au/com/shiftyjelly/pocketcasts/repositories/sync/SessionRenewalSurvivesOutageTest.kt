package au.com.shiftyjelly.pocketcasts.repositories.sync

import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.RefreshToken
import au.com.shiftyjelly.pocketcasts.servers.sync.SyncServiceManager
import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import retrofit2.HttpException
import retrofit2.Response

/**
 * A renewal the network could not deliver is not a refusal.
 *
 * The user's session is refused only when the account service says so — a `401` on the refresh
 * route. A timeout, an offline device or a `503` says nothing about the credential: the session is
 * still good and the app only needs to ask again later. Failing closed (handing out no token) is
 * right; deciding the credential is revoked is not, because whoever is told "refused" drops the
 * session — voice sharing would drop the user's consent and local data over a tunnel.
 */
class SessionRenewalSurvivesOutageTest {

    private val refresh = RefreshToken("refresh-1")

    private fun refresher(service: SyncServiceManager): AurisSessionRefresher {
        val accounts = mock<SyncAccountManager> {
            on { getAccount() }.thenReturn(au.com.shiftyjelly.pocketcasts.repositories.sync.refresherTestAccount())
            on { getRefreshToken(any()) }.thenReturn(refresh)
        }
        return AurisSessionRefresher(accounts, service, NoTermsFeeding)
    }

    private fun offline(): SyncServiceManager = mock {
        on { aurisRefresh(any()) }.thenAnswer { throw IOException("network unreachable") }
    }

    private fun http(code: Int): SyncServiceManager = mock {
        on { aurisRefresh(any()) }.thenAnswer {
            throw HttpException(Response.error<Unit>(code, "".toResponseBody(null)))
        }
    }

    @Test
    fun `an offline renewal keeps the session`() = runBlocking {
        val outcome = refresher(offline()).renew(AccessToken("access-old"))
        assertTrue(outcome is SessionRenewal.Unavailable)
    }

    @Test
    fun `a server outage during renewal keeps the session`() = runBlocking {
        assertTrue(refresher(http(503)).renew(AccessToken("access-old")) is SessionRenewal.Unavailable)
        return@runBlocking Unit
    }

    @Test
    fun `a rate-limited renewal keeps the session`() = runBlocking {
        assertTrue(refresher(http(429)).renew(AccessToken("access-old")) is SessionRenewal.Unavailable)
        return@runBlocking Unit
    }

    @Test
    fun `a request timeout keeps the session`() = runBlocking {
        assertTrue(refresher(http(408)).renew(AccessToken("access-old")) is SessionRenewal.Unavailable)
        return@runBlocking Unit
    }

    @Test
    fun `a refused renewal ends it`() = runBlocking {
        val accounts = mock<SyncAccountManager> {
            on { getAccount() }.thenReturn(au.com.shiftyjelly.pocketcasts.repositories.sync.refresherTestAccount())
            on { getRefreshToken(any()) }.thenReturn(refresh)
        }
        val service = http(401)

        val outcome = AurisSessionRefresher(accounts, service, NoTermsFeeding).renew(AccessToken("access-old"))

        assertEquals(SessionRenewal.Refused, outcome)
        // THIS is a refusal: the service said the credential is no good, so both tokens go.
        verify(accounts).invalidateSessionIfCurrent(refresh)
    }

    @Test
    fun `a successful renewal returns the new token`() = runBlocking {
        val service = mock<SyncServiceManager> {
            on { aurisRefresh(any()) }.thenReturn(refresherTestSession("access-new", "refresh-2"))
        }
        val accounts = mock<SyncAccountManager> {
            on { getAccount() }.thenReturn(au.com.shiftyjelly.pocketcasts.repositories.sync.refresherTestAccount())
            on { getRefreshToken(any()) }.thenReturn(refresh)
        }

        val outcome = AurisSessionRefresher(accounts, service, NoTermsFeeding).renew(AccessToken("access-old"))

        assertEquals(SessionRenewal.Renewed(AccessToken("access-new")), outcome)
        // The rotation is stored: the rotated refresh token first, then the access token it vouches for.
        verify(accounts).setRefreshToken(RefreshToken("refresh-2"))
        verify(accounts).setAccessToken(AccessToken("access-new"))
    }
}
