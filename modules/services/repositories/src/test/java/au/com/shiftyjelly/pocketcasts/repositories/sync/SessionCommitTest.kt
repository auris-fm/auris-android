package au.com.shiftyjelly.pocketcasts.repositories.sync

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.AccountConstants
import au.com.shiftyjelly.pocketcasts.preferences.RefreshToken
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.repositories.cloud.SyncAccountTokenProviding
import au.com.shiftyjelly.pocketcasts.repositories.notification.NotificationManager
import au.com.shiftyjelly.pocketcasts.servers.sync.LoginIdentity
import au.com.shiftyjelly.pocketcasts.servers.sync.SyncServiceManager
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisAccount
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisSession
import com.automattic.eventhorizon.EventHorizon
import com.squareup.moshi.Moshi
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * The two ways a session commit can go wrong quietly: an account entry that never took the new
 * credentials (the next launch's discard would delete a live account), and a Google session with
 * no email naming an account that cannot exist.
 */
@RunWith(RobolectricTestRunner::class)
class SessionCommitTest {

    @Test
    fun `re-adding an existing account rewrites the password and the marks`() {
        val account = Account("user@example.com", AccountConstants.ACCOUNT_TYPE)
        val accountManager: AccountManager = mock()
        whenever(accountManager.getAccountsByType(AccountConstants.ACCOUNT_TYPE)).thenReturn(arrayOf(account))
        // The account was already there: addAccountExplicitly keeps the OLD password and userdata.
        whenever(accountManager.addAccountExplicitly(org.mockito.kotlin.any(), org.mockito.kotlin.any(), org.mockito.kotlin.any()))
            .thenReturn(false)

        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val manager = SyncAccountManagerImpl(mock(), accountManager, RefreshTokenWrapper { key })
        manager.addAccount(
            email = "user@example.com",
            uuid = "uuid-1",
            refreshToken = RefreshToken("refresh-rotated"),
            accessToken = AccessToken("access-1"),
            loginIdentity = LoginIdentity.Google,
        )

        // The password is rewritten with the wrapped token: the stored value must not be the plaintext.
        val password = argumentCaptor<String>()
        verify(accountManager).setPassword(eq(account), password.capture())
        assertTrue(
            "the rewritten password is the wrapped token",
            RefreshTokenWrapper { key }.isWrapped(password.firstValue),
        )
        assertEquals("refresh-rotated", RefreshTokenWrapper { key }.unwrap(password.firstValue))
        verify(accountManager).setUserData(account, AccountConstants.UUID, "uuid-1")
    }

    @Test
    fun `a Google session with no email names the account by its id`() = runBlocking {
        val accounts = mock<SyncAccountManager>()
        val service = mock<SyncServiceManager> {
            on { aurisGoogleSignIn(any()) }.thenReturn(
                AurisSession(
                    accessToken = AccessToken("access-1"),
                    refreshToken = RefreshToken("refresh-1"),
                    expiresIn = 900,
                    account = AurisAccount(id = "acc_123", email = null),
                ),
            )
        }
        val manager = SyncManagerImpl(
            eventHorizon = EventHorizon(au.com.shiftyjelly.pocketcasts.analytics.testing.TestEventSink()),
            context = RuntimeEnvironment.getApplication() as Context,
            settings = mock<Settings>(),
            syncAccountManager = accounts,
            syncServiceManager = service,
            sessionRefresher = mock(),
            moshi = Moshi.Builder().build(),
            notificationManager = mock<NotificationManager>(),
        )

        manager.aurisSignInWithGoogle(
            idToken = "id-token",
            signInSource = SignInSource.UserInitiated.SignInViewModel,
        )

        val email = argumentCaptor<String>()
        verify(accounts).addAccount(email.capture(), eq("acc_123"), any(), any(), any())
        assertEquals("Account(\"\") throws; the id names the account instead", "acc_123", email.firstValue)
    }
}
