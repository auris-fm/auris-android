package au.com.shiftyjelly.pocketcasts.repositories.sync

import android.accounts.Account
import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.AccountConstants
import au.com.shiftyjelly.pocketcasts.preferences.RefreshToken
import au.com.shiftyjelly.pocketcasts.servers.sync.SyncServiceManager
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import retrofit2.HttpException
import retrofit2.Response

/**
 * The refresher is the only path that spends the stored refresh token. Rotation means a second
 * spender is a replay, and the service answers a replay by revoking the whole chain — so two
 * concurrent renewals must produce one `/refresh`, and the queued caller must come back with the
 * token the first one stored.
 */
class AurisSessionRefresherTest {

    private val account = Account("user@example.com", AccountConstants.ACCOUNT_TYPE)
    private val refresh = RefreshToken("refresh-1")

    /** In-memory token store: setRefreshToken/setAccessToken actually change what gets read back. */
    private class Store {
        var refresh: RefreshToken? = RefreshToken("refresh-1")
        var access: AccessToken? = AccessToken("access-old")
    }

    private fun refresher(service: SyncServiceManager, store: Store): AurisSessionRefresher {
        val accounts = mock<SyncAccountManager> {
            on { getAccount() }.thenReturn(account)
            on { peekAccessToken(any()) }.thenAnswer { store.access }
            on { getRefreshToken(any()) }.thenAnswer { store.refresh }
        }
        whenever(accounts.setRefreshToken(any())).thenAnswer { store.refresh = it.getArgument(0) }
        whenever(accounts.setAccessToken(any())).thenAnswer { store.access = it.getArgument(0) }
        return AurisSessionRefresher(accounts, service)
    }

    private fun mockService(access: String = "access-new", refresh: String = "refresh-2"): SyncServiceManager = mock {
        on { aurisRefresh(any()) }.thenAnswer { refresherTestSession(access, refresh) }
    }

    @Test
    fun `two concurrent 401 retries refresh exactly once`() = runBlocking {
        var calls = 0
        val arrived = CountDownLatch(1)
        val slow = mock<SyncServiceManager> {
            on { aurisRefresh(any()) }.thenAnswer {
                calls++
                arrived.countDown()
                Thread.sleep(200) // hold the first caller in the critical section
                refresherTestSession("access-new", "refresh-2")
            }
        }
        val session = refresher(slow, Store())

        val first = async(Dispatchers.IO) { session.renew(AccessToken("access-old")) }
        assertTrue(arrived.await(5, TimeUnit.SECONDS))
        val second = async(Dispatchers.IO) { session.renew(AccessToken("access-old")) }

        assertEquals(SessionRenewal.Renewed(AccessToken("access-new")), first.await())
        assertEquals("the queued caller uses what the first one stored", SessionRenewal.Renewed(AccessToken("access-new")), second.await())
        assertEquals("one rotation, not a replay", 1, calls)
    }

    @Test
    fun `two callers that observed no token still refresh exactly once`() = runBlocking {
        // The AccountManager authenticator path arrives after an invalidate, so its observed
        // token is null. Two such callers queueing must still produce a single rotation.
        var calls = 0
        val arrived = CountDownLatch(1)
        val slow = mock<SyncServiceManager> {
            on { aurisRefresh(any()) }.thenAnswer {
                calls++
                arrived.countDown()
                Thread.sleep(200)
                refresherTestSession("access-new", "refresh-2")
            }
        }
        // The authenticator path arrives after an invalidate, so nothing is stored when the
        // first caller asks.
        val store = Store().apply { access = null }
        val session = refresher(slow, store)

        val first = async(Dispatchers.IO) { session.renew(null) }
        assertTrue(arrived.await(5, TimeUnit.SECONDS))
        val second = async(Dispatchers.IO) { session.renew(null) }

        assertEquals(SessionRenewal.Renewed(AccessToken("access-new")), first.await())
        assertEquals(SessionRenewal.Renewed(AccessToken("access-new")), second.await())
        assertEquals(1, calls)
    }

    @Test
    fun `a 401 on refresh clears both tokens only while they are the ones sent`() = runBlocking {
        val refused = mock<SyncServiceManager> {
            on { aurisRefresh(any()) }.thenAnswer {
                throw HttpException(Response.error<Unit>(401, "".toResponseBody(null)))
            }
        }
        val store = Store()
        val accounts = mock<SyncAccountManager> {
            on { getAccount() }.thenReturn(account)
            on { peekAccessToken(any()) }.thenAnswer { store.access }
            on { getRefreshToken(any()) }.thenAnswer { store.refresh }
        }
        val session = AurisSessionRefresher(accounts, refused)

        assertEquals(SessionRenewal.Refused, session.renew(AccessToken("access-old")))
        val captor = argumentCaptor<RefreshToken>()
        verify(accounts).invalidateSessionIfCurrent(captor.capture())
        assertEquals("the refused token, not a racing rotation's", "refresh-1", captor.firstValue.value)
    }

    @Test
    fun `an outage is not a refusal`() = runBlocking {
        val offline = mock<SyncServiceManager> {
            on { aurisRefresh(any()) }.thenAnswer { throw IOException("network unreachable") }
        }
        val store = Store()
        val accounts = mock<SyncAccountManager> {
            on { getAccount() }.thenReturn(account)
            on { peekAccessToken(any()) }.thenAnswer { store.access }
            on { getRefreshToken(any()) }.thenAnswer { store.refresh }
        }
        val session = AurisSessionRefresher(accounts, offline)

        val outcome = session.renew(AccessToken("access-old"))
        assertTrue(outcome is SessionRenewal.Unavailable)
        verify(accounts, never()).invalidateSessionIfCurrent(any())
        verify(accounts, never()).setRefreshToken(any())
        assertEquals("the session's tokens stand", "refresh-1", store.refresh?.value)
    }

    @Test
    fun `a busy Keystore fails the renewal as an error and does not end the session`() = runBlocking {
        val accounts = mock<SyncAccountManager> {
            on { getAccount() }.thenReturn(account)
            on { peekAccessToken(any()) }.thenAnswer { AccessToken("access-old") }
            on { getRefreshToken(any()) }.thenThrow(RefreshTokenWrapper.TransientFailure())
        }
        val service = mock<SyncServiceManager>()
        val session = AurisSessionRefresher(accounts, service)

        val error = runCatching { session.renew(AccessToken("access-old")) }.exceptionOrNull()

        assertTrue(
            "a busy Keystore fails the renewal as an ordinary error, not a refusal or missing token",
            error is RefreshTokenWrapper.TransientFailure,
        )
        verify(accounts, never()).invalidateSessionIfCurrent(any())
        verify(service, never()).aurisRefresh(any())
        Unit
    }

    @Test
    fun `a renewal stores the rotated refresh token before the new access token`() = runBlocking {
        val order = mutableListOf<String>()
        val service = mockService()
        val accounts = mock<SyncAccountManager> {
            on { getAccount() }.thenReturn(account)
            on { peekAccessToken(any()) }.thenAnswer { AccessToken("access-old") }
            on { getRefreshToken(any()) }.thenReturn(refresh)
        }
        whenever(accounts.setRefreshToken(any())).then {
            order.add("refresh")
            Unit
        }
        whenever(accounts.setAccessToken(any())).then {
            order.add("access")
            Unit
        }

        AurisSessionRefresher(accounts, service).renew(AccessToken("access-old"))

        assertEquals(listOf("refresh", "access"), order)
        verify(accounts, times(1)).setRefreshToken(RefreshToken("refresh-2"))
        verify(accounts).setAccessToken(AccessToken("access-new"))
    }

    @Test
    fun `a rate limit keeps the session`() = runBlocking {
        val limited = mock<SyncServiceManager> {
            on { aurisRefresh(any()) }.thenAnswer {
                throw HttpException(Response.error<Unit>(429, "".toResponseBody(null)))
            }
        }
        val store = Store()
        val accounts = mock<SyncAccountManager> {
            on { getAccount() }.thenReturn(account)
            on { peekAccessToken(any()) }.thenAnswer { store.access }
            on { getRefreshToken(any()) }.thenAnswer { store.refresh }
        }

        val outcome = AurisSessionRefresher(accounts, limited).renew(AccessToken("access-old"))

        assertTrue(outcome is SessionRenewal.Unavailable)
        verify(accounts, never()).invalidateSessionIfCurrent(any())
        assertEquals("refresh-1", store.refresh?.value)
    }
}

/** The Account refresher tests share, since the type carries no behaviour here. */
internal fun refresherTestAccount(): android.accounts.Account = android.accounts.Account("user@example.com", AccountConstants.ACCOUNT_TYPE)

/** The AurisSession refresher tests construct directly; only the token fields matter to them. */
internal fun refresherTestSession(access: String, refresh: String) = au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisSession(
    accessToken = AccessToken(access),
    refreshToken = RefreshToken(refresh),
    expiresIn = 900,
    account = au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisAccount(id = "acc_1"),
)
