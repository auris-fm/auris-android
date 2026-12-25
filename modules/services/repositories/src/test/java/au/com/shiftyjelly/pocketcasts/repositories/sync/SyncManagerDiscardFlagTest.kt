package au.com.shiftyjelly.pocketcasts.repositories.sync

import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.repositories.notification.NotificationManager
import au.com.shiftyjelly.pocketcasts.servers.sync.SyncServiceManager
import android.content.Context
import com.automattic.eventhorizon.EventHorizon
import com.squareup.moshi.Moshi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.any
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * The signed-in flag is seeded during Hilt injection, before any of this runs, so a discard that
 * removes an account has to say "signed out" itself — a UI built against the seeded observable
 * would otherwise act on a state the account list no longer supports.
 */
@RunWith(RobolectricTestRunner::class)
class SyncManagerDiscardFlagTest {

    private fun syncManager(
        accounts: SyncAccountManager,
        refresher: AurisSessionRefresher = mock(),
        service: SyncServiceManager = mock(),
    ): SyncManagerImpl =
        SyncManagerImpl(
            eventHorizon = EventHorizon(au.com.shiftyjelly.pocketcasts.analytics.testing.TestEventSink()),
            context = RuntimeEnvironment.getApplication() as Context,
            settings = mock<Settings>(),
            syncAccountManager = accounts,
            syncServiceManager = service,
            sessionRefresher = refresher,
            moshi = Moshi.Builder().build(),
            notificationManager = mock(),
        )

    @Test
    fun `removing the last legacy account says signed out`() = runBlocking {
        val accounts = mock<SyncAccountManager> {
            on { isLoggedIn() }.thenReturn(true)
            on { discardLegacySession() }.thenReturn(1)
        }

        val manager = syncManager(accounts)
        // The seeded flag says signed-in: that is the stale state the discard has to correct.
        assertTrue(manager.isLoggedInObservable.value ?: false)
        // The legacy account was the only one: what remains is signed-out.
        whenever(accounts.isLoggedIn()).thenReturn(false)

        manager.discardLegacySession()

        assertFalse("the discard reads what remains", manager.isLoggedInObservable.value ?: true)
    }

    @Test
    fun `an auris account beside the legacy one stays and keeps the flag`() = runBlocking {
        val accounts = mock<SyncAccountManager> {
            on { isLoggedIn() }.thenReturn(true)
            on { discardLegacySession() }.thenReturn(1)
        }

        val manager = syncManager(accounts)
        manager.discardLegacySession()

        // signOut() removes every account of the type, so the discard must not call it: the
        // marked Auris account beside the removed legacy one is live and stays.
        verify(accounts, never()).signOut()
        assertTrue("the auris session keeps the app signed in", manager.isLoggedInObservable.value ?: false)
    }

    @Test
    fun `nothing discarded leaves the flag alone`() = runBlocking {
        val accounts = mock<SyncAccountManager> {
            on { isLoggedIn() }.thenReturn(true)
            on { discardLegacySession() }.thenReturn(0)
        }

        val manager = syncManager(accounts)
        manager.discardLegacySession()

        assertTrue("no account removed, no flag change", manager.isLoggedInObservable.value ?: false)
    }

    @Test
    fun `a completed deletion goes through the full sign-out path`() = runBlocking {
        val accounts = mock<SyncAccountManager>()
        val service = mock<SyncServiceManager>()
        val refresher = mock<AurisSessionRefresher>()
        runBlocking {
            whenever(accounts.getAccessToken()).thenReturn(AccessToken("access-1"))
            whenever(refresher.renew(org.mockito.kotlin.anyOrNull()))
                .thenReturn(SessionRenewal.Renewed(AccessToken("access-1")))
            whenever(service.aurisDeleteAccount(any()))
                .thenReturn(retrofit2.Response.success(null))
        }
        val manager = syncManager(accounts, refresher = refresher, service = service)

        manager.deleteAccount()

        // The full path, not only the account entry: the session-end work (voice sharing consent,
        // local cleanup) hangs off signOut, and the flag has to drop whatever screen is showing.
        org.mockito.kotlin.verify(accounts).signOut()
        assertFalse(manager.isLoggedInObservable.value ?: true)
    }
}
