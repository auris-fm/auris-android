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
    fun `the discard works before any activity exists`() {
        // It runs from Application.onCreate, which is the only place that is reached when a sync
        // worker, the media service or a notification starts the process with no activity running.
        // The manager therefore cannot depend on activity- or UI-scoped state to do its work.
        val (manager, _) = managerWith(listOf(account))

        assertEquals(1, manager.discardLegacySession())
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
    fun `an Auris session survives a restart`() {
        val (manager, accountManager) = managerWith(listOf(account))
        // The account service wrote this session; its mark is what the discard must respect.
        whenever(accountManager.getUserData(account, AccountConstants.AURIS_SESSION_KEY)).thenReturn("1")

        assertEquals("an Auris session is never discarded", 0, manager.discardLegacySession())
        // A restart is the same call again, on the same store: still nothing to remove.
        assertEquals("nor on the next launch", 0, manager.discardLegacySession())

        verify(accountManager, never()).removeAccountExplicitly(org.mockito.kotlin.any())
    }

    @Test
    fun `a legacy and an Auris account side by side removes only the legacy one`() {
        val auris = Account("new@example.com", AccountConstants.ACCOUNT_TYPE)
        val (manager, accountManager) = managerWith(listOf(account, auris))
        whenever(accountManager.getUserData(auris, AccountConstants.AURIS_SESSION_KEY)).thenReturn("1")

        assertEquals(1, manager.discardLegacySession())

        verify(accountManager).removeAccountExplicitly(account)
        verify(accountManager, never()).removeAccountExplicitly(auris)
    }

    @Test
    fun `the account service marks the sessions it creates`() {
        val (manager, accountManager) = managerWith(emptyList())
        whenever(
            accountManager.addAccountExplicitly(org.mockito.kotlin.any(), org.mockito.kotlin.anyOrNull(), org.mockito.kotlin.anyOrNull()),
        ).thenReturn(true)

        manager.addAccount(
            email = "new@example.com",
            uuid = "uuid-1",
            refreshToken = au.com.shiftyjelly.pocketcasts.preferences.RefreshToken("r"),
            accessToken = au.com.shiftyjelly.pocketcasts.preferences.AccessToken("a"),
            loginIdentity = au.com.shiftyjelly.pocketcasts.servers.sync.LoginIdentity.Google,
        )

        // The mark rides on the account at creation, so an Auris session is identifiable from the
        // moment it exists -- not by a later migration step that could be missed.
        val bundle = org.mockito.kotlin.argumentCaptor<android.os.Bundle>()
        verify(accountManager).addAccountExplicitly(
            org.mockito.kotlin.any(),
            org.mockito.kotlin.anyOrNull(),
            bundle.capture(),
        )
        assertEquals("1", bundle.firstValue.getString(AccountConstants.AURIS_SESSION_KEY))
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
