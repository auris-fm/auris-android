package au.com.shiftyjelly.pocketcasts.repositories.sync

import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.RefreshToken
import au.com.shiftyjelly.pocketcasts.repositories.cloud.SyncAccountTokenProviding
import au.com.shiftyjelly.pocketcasts.servers.sync.SyncServiceManager
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import retrofit2.HttpException
import okhttp3.ResponseBody.Companion.toResponseBody
import retrofit2.Response

/**
 * A renewal the network could not deliver is not a refusal.
 *
 * The user's session is refused only when the account service says so — a `401`/`403` on the
 * refresh route. A timeout, an offline device or a `503` says nothing about the credential: the
 * session is still good and the app only needs to ask again later.
 *
 * Treating that as a refusal is destructive and quiet. The holder of the credential is told it is
 * dead, so voice sharing drops the user's consent and local data over a tunnel; the user then has
 * to consent again for a session that never went away. Failing closed (holding no token) is right;
 * deciding the credential is revoked is not.
 */
class SessionRenewalSurvivesOutageTest {

    private val refresh = RefreshToken("refresh-1")

    private fun accountManager(): SyncAccountManager {
        val manager: SyncAccountManager = mock()
        runBlocking {
            whenever(manager.getRefreshToken(any())).thenReturn(refresh)
            whenever(manager.getRefreshToken()).thenReturn(refresh)
            whenever(manager.getAccessToken()).thenReturn(AccessToken("access-old"))
        }
        return manager
    }

    @Test
    fun `an offline renewal keeps the session`() = runBlocking {
        val service: SyncServiceManager = mock()
        whenever(service.aurisRefresh(any())).thenAnswer {
            // An offline socket surfaces as a runtime failure in this call path, not a checked one.
            throw java.net.UnknownHostException("network unreachable")
        }
        val accounts = accountManager()

        val result = SyncAccountTokenProviding(accounts, service).refreshAccessToken()

        assertNull("no token to hand out, which is fail-closed", result)
        // The session itself is intact: a 503 is not a refusal.
        org.mockito.kotlin.verify(accounts, org.mockito.kotlin.never()).invalidateAccessToken()
        assertEquals("the refresh token is untouched", "refresh-1", accounts.getRefreshToken()?.value)
    }

    @Test
    fun `a server outage during renewal keeps the session`() = runBlocking {
        val service: SyncServiceManager = mock()
        whenever(service.aurisRefresh(any())).thenThrow(HttpException(Response.error<Unit>(503, "".toResponseBody(null))))
        val accounts = accountManager()

        val result = SyncAccountTokenProviding(accounts, service).refreshAccessToken()

        assertNull(result)
        verify(accounts, org.mockito.kotlin.never()).invalidateAccessToken()
    }

    @Test
    fun `a rate-limited renewal keeps the session`() = runBlocking {
        val service: SyncServiceManager = mock()
        whenever(service.aurisRefresh(any())).thenThrow(HttpException(Response.error<Unit>(429, "".toResponseBody(null))))
        val accounts = accountManager()

        val result = SyncAccountTokenProviding(accounts, service).refreshAccessToken()

        assertNull("no token to hand out", result)
        // 429 says "slow down", not "your credential is bad". Ending the session here would drop
        // the user's consent and saved audio because a rate limiter fired.
        verify(accounts, org.mockito.kotlin.never()).invalidateAccessToken()
    }

    @Test
    fun `a request timeout keeps the session`() = runBlocking {
        val service: SyncServiceManager = mock()
        whenever(service.aurisRefresh(any())).thenThrow(HttpException(Response.error<Unit>(408, "".toResponseBody(null))))
        val accounts = accountManager()

        val result = SyncAccountTokenProviding(accounts, service).refreshAccessToken()

        assertNull(result)
        verify(accounts, org.mockito.kotlin.never()).invalidateAccessToken()
    }

    @Test
    fun `a refused renewal ends it`() = runBlocking {
        val service: SyncServiceManager = mock()
        whenever(service.aurisRefresh(any())).thenThrow(HttpException(Response.error<Unit>(401, "".toResponseBody(null))))
        val accounts = accountManager()

        val result = SyncAccountTokenProviding(accounts, service).refreshAccessToken()

        assertNull(result)
        // THIS is a refusal: the service said the credential is no good, so it is dropped.
        verify(accounts).invalidateAccessToken()
    }

    @Test
    fun `a successful renewal returns the new token`() = runBlocking {
        val service: SyncServiceManager = mock()
        whenever(service.aurisRefresh(any())).thenReturn(
            au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisSession(
                accessToken = AccessToken("access-new"),
                refreshToken = RefreshToken("refresh-2"),
                expiresIn = 3600,
                account = au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisAccount(id = "acct-1"),
            ),
        )
        val accounts = accountManager()

        val result = SyncAccountTokenProviding(accounts, service).refreshAccessToken()

        assertEquals("access-new", result)
        verify(accounts).setRefreshToken(any())
        assertNotNull(result)
    }
}
