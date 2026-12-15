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
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.junit.runner.RunWith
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

    private fun managerWith(service: SyncServiceManager): SyncManagerImpl {
        val accountManager: SyncAccountManager = mock()
        runBlocking { whenever(accountManager.getAccessToken()).thenReturn(token) }
        return SyncManagerImpl(
            eventHorizon = mock(),
            context = org.robolectric.RuntimeEnvironment.getApplication(),
            settings = mock<Settings>(),
            syncAccountManager = accountManager,
            syncServiceManager = service,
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
        verify(service).aurisDeleteAccount(token)
        verify(service, never()).deleteAccount(any())
    }

    @Test
    fun `a refused deletion is reported as a failure`(): Unit = runBlocking {
        val service: SyncServiceManager = mock()
        whenever(service.aurisDeleteAccount(any())).thenReturn(Response.error(403, "".toResponseBody(null)))

        val result = managerWith(service).deleteAccount()

        assertFalse("a refused deletion is not a success", result.success == true)
    }
}
