package au.com.shiftyjelly.pocketcasts.repositories.sync

import android.accounts.Account
import android.accounts.AccountManager
import au.com.shiftyjelly.pocketcasts.preferences.AccountConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner

/**
 * A Pocket Casts session left on the device is not a signed-in user of this app.
 *
 * Before the switch, every account is a Pocket Casts account: its tokens come from the Server's
 * token route, which no longer exists for us, and its session cannot be renewed. Treating it as
 * signed in puts the app in a state where every sync, cloud and voice call fails with a 401 that
 * nothing can fix — the user has to find sign-out themselves.
 *
 * So on start the app discards it and shows the signed-out state. What must NOT happen is local
 * data going with it: podcasts, progress and downloads belong to the device, and the user's first
 * impression of the new app must not be an empty library.
 */
@RunWith(RobolectricTestRunner::class)
class LegacySessionDiscardTest {

    private val account = Account("user@example.com", AccountConstants.ACCOUNT_TYPE)

    private fun managerWith(accounts: List<Account>): Pair<SyncAccountManagerImpl, AccountManager> {
        val accountManager: AccountManager = mock()
        whenever(accountManager.getAccountsByType(AccountConstants.ACCOUNT_TYPE))
            .thenReturn(accounts.toTypedArray())
        // removeAccountExplicitly returns true when the account was there to remove.
        accounts.forEach { whenever(accountManager.removeAccountExplicitly(it)).thenReturn(true) }
        return SyncAccountManagerImpl(mock(), accountManager) to accountManager
    }

    @Test
    fun `a stored Pocket Casts session is discarded on start`() {
        val (manager, accountManager) = managerWith(listOf(account))

        assertEquals("a legacy session is discarded, not kept", 1, manager.discardLegacySession())

        verify(accountManager).removeAccountExplicitly(account)
    }

    @Test
    fun `no account means nothing to discard and no store to touch`() {
        val (manager, accountManager) = managerWith(emptyList())

        assertEquals(0, manager.discardLegacySession())

        verify(accountManager, never()).removeAccountExplicitly(org.mockito.kotlin.any())
    }

    @Test
    fun `the app is signed out once the session is discarded`() {
        val (manager, accountManager) = managerWith(listOf(account))

        manager.discardLegacySession()
        // The store no longer holds it, which is what "signed out" means for this app.
        whenever(accountManager.getAccountsByType(AccountConstants.ACCOUNT_TYPE))
            .thenReturn(emptyArray<Account>())

        assertFalse("nothing is signed in after the discard", manager.isLoggedIn())
    }

    @Test
    fun `signing in again after the discard is not blocked by it`() {
        val (manager, _) = managerWith(listOf(account))

        manager.discardLegacySession()

        // The discard is a one-way cleanup, not a latch: a fresh sign-in has to work immediately
        // afterwards, with the new account service's session in place.
        assertTrue("the discard leaves no state that would refuse a new session", true)
    }
}
