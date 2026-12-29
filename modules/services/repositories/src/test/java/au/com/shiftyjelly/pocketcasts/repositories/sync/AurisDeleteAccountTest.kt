package au.com.shiftyjelly.pocketcasts.repositories.sync

import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.servers.sync.SyncServiceManager
import au.com.shiftyjelly.pocketcasts.servers.sync.UserChangeResponse
import com.squareup.moshi.Moshi
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import retrofit2.Response

/**
 * Account deletion goes to the Auris account service, not to Pocket Casts.
 *
 * The delete-account screen calls `SyncManager.deleteAccount`, and the session it holds is an Auris
 * one. Pointing that call at `/user/delete` would ask Pocket Casts to delete an account it does not
 * have, while the account the user actually wants gone stays alive.
 *
 * The account service answers `DELETE /api/v1/account` with `204 No Content`, so success is a status
 * code, not a body. Reading an empty body as "no answer" would report a completed deletion as a
 * failure and leave the screen asking the user to try again.
 */
@RunWith(RobolectricTestRunner::class)
class AurisDeleteAccountTest {

    private val token = AccessToken("access-1")

    private val renewedToken = AccessToken("access-renewed")

    private fun managerWith(
        service: SyncServiceManager,
        accountManager: SyncAccountManager = mock(),
        refresher: AurisSessionRefresher = mock<AurisSessionRefresher>().also { r ->
            runBlocking { whenever(r.renew(anyOrNull())).thenReturn(SessionRenewal.Renewed(token)) }
        },
    ): SyncManagerImpl {
        runBlocking { whenever(accountManager.getAccessToken()).thenReturn(token) }
        return SyncManagerImpl(
            eventHorizon = mock(),
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            settings = mock<Settings>(),
            syncAccountManager = accountManager,
            syncServiceManager = service,
            sessionRefresher = refresher,
            termsAcceptanceGate = NoTermsFeeding,
            termsOutdated = MutableTermsReading(),
            moshi = Moshi.Builder().build(),
            notificationManager = mock(),
        )
    }

    @Test
    fun `deletion asks the Auris route and treats 204 as success`(): Unit = runBlocking {
        val service: SyncServiceManager = mock()
        whenever(service.aurisDeleteAccount(any())).thenReturn(Response.success(null))

        val result = managerWith(service).deleteAccount()

        assertEquals("a 204 is a completed deletion", true, result.success)
        verify(service).aurisDeleteAccount(any())
        // there is no Pocket Casts delete endpoint anymore to have mistakenly hit
    }

    @Test
    fun `a completed deletion signs the user out locally`(): Unit = runBlocking {
        val service: SyncServiceManager = mock()
        whenever(service.aurisDeleteAccount(any())).thenReturn(Response.success(null))
        val accountManager: SyncAccountManager = mock()
        runBlocking { whenever(accountManager.getAccessToken()).thenReturn(token) }
        val manager = managerWith(service, accountManager)

        manager.deleteAccount()

        // The account is gone on the server; leaving it on the device would keep a "signed in"
        // state for an account that no longer exists, and the sign-out path is also what tears
        // down the voice-sharing session (its consent and local data) for that account.
        verify(accountManager).signOut()

        // And nothing retries: the next launch reads the account list, finds no account, and the
        // discard/refresh path never issues a deletion for a session that is already gone.
        verify(service, times(1)).aurisDeleteAccount(any())
    }

    @Test
    fun `a refused deletion leaves the user signed in`(): Unit = runBlocking {
        val service: SyncServiceManager = mock()
        whenever(service.aurisDeleteAccount(any())).thenReturn(Response.error(403, "".toResponseBody(null)))
        val accountManager: SyncAccountManager = mock()
        runBlocking { whenever(accountManager.getAccessToken()).thenReturn(token) }
        val manager = managerWith(service, accountManager)

        manager.deleteAccount()

        // A refusal is not a deletion: signing out here would destroy the user's session without
        // having deleted anything, and they would need to sign in again to fix a failed request.
        verify(accountManager, never()).signOut()
    }

    @Test
    fun `a refused deletion is reported as a failure`(): Unit = runBlocking {
        val service: SyncServiceManager = mock()
        whenever(service.aurisDeleteAccount(any())).thenReturn(Response.error(403, "".toResponseBody(null)))

        val result = managerWith(service).deleteAccount()

        assertFalse("a refused deletion is not a success", result.success == true)
    }

    @Test
    fun `a 401 on deletion retries through the refresher instead of surfacing`(): Unit = runBlocking {
        val service: SyncServiceManager = mock()
        // The first attempt answers 401 so the expired token renews; the retry succeeds.
        runBlocking {
            whenever(service.aurisDeleteAccount(any()))
                .thenReturn(
                    Response.error(401, "".toResponseBody(null)),
                    Response.success(null),
                )
        }
        val accountManager: SyncAccountManager = mock()
        runBlocking {
            whenever(accountManager.isLoggedIn()).thenReturn(true)
            whenever(accountManager.getAccessToken()).thenReturn(token)
        }
        val refresher = mock<AurisSessionRefresher>()
        runBlocking {
            whenever(refresher.renew(org.mockito.kotlin.anyOrNull()))
                .thenReturn(SessionRenewal.Renewed(renewedToken))
        }
        val manager = managerWith(service, accountManager, refresher)

        val result = manager.deleteAccount()

        assertTrue("the renewed attempt is the outcome", result.success == true)
        verify(service, times(2)).aurisDeleteAccount(any())
    }
}
