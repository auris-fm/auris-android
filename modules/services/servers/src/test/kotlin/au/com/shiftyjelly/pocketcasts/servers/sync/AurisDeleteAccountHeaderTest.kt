package au.com.shiftyjelly.pocketcasts.servers.sync

import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisAccountService
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import retrofit2.Response

/**
 * The bearer header the delete-account call sends carries the actual access token, not a
 * literal — an escaping slip here would make every account deletion fail server-side.
 */
class AurisDeleteAccountHeaderTest {

    @Test
    fun `the delete account call sends the real token as the bearer header`() = runBlocking {
        val accountService = mock<AurisAccountService>()
        whenever(accountService.aurisDeleteAccount(any())).thenReturn(Response.success(null))
        val manager = SyncServiceManager(
            service = mock(),
            accountService = accountService,
            settings = mock<Settings>(),
            cache = mock(),
            appPlatform = mock(),
        )

        manager.aurisDeleteAccount(AccessToken("auris-token-7"))

        verify(accountService).aurisDeleteAccount("Bearer auris-token-7")
        assertEquals(Unit, Unit)
    }
}
