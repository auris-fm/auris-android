package au.com.shiftyjelly.pocketcasts.repositories.sync

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.AccountConstants
import au.com.shiftyjelly.pocketcasts.preferences.RefreshToken
import au.com.shiftyjelly.pocketcasts.servers.sync.LoginIdentity
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The refresh token is wrapped with an AES-GCM key before it reaches AccountManager and unwrapped
 * on read. These tests pin the three promises: a wrapped round-trip, a legacy plaintext token
 * migrated on first read, and an unwrap failure signing the user out instead of crashing or
 * serving the stored bytes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class RefreshTokenWrapperTest {

    private val context: Context = RuntimeEnvironment.getApplication()

    private fun fakeKey(): SecretKey {
        val generator = KeyGenerator.getInstance("AES")
        generator.init(256)
        return generator.generateKey()
    }

    private fun newAccountManager(): AccountManager {
        val accountManager = AccountManager.get(context)
        accountManager.getAccountsByType(AccountConstants.ACCOUNT_TYPE).forEach { accountManager.removeAccountExplicitly(it) }
        return accountManager
    }

    private fun account(): Account = Account("test@example.com", AccountConstants.ACCOUNT_TYPE)

    private fun realAuth(accountManager: AccountManager, key: () -> SecretKey): SyncAccountManagerImpl = SyncAccountManagerImpl(
        tokenErrorNotification = TokenErrorNotification(mock(), context),
        accountManager = accountManager,
        refreshTokenWrapper = RefreshTokenWrapper(key),
    )

    @Test
    fun `a wrapped token round-trips and is not stored plaintext`() {
        val accountManager = newAccountManager()
        val key = fakeKey()
        val auth = realAuth(accountManager) { key }
        auth.addAccount("test@example.com", "uuid-1", RefreshToken("refresh-secret"), AccessToken("access"), LoginIdentity.PocketCasts)

        val stored = accountManager.getPassword(account())
        assertNotNull(stored)
        assertFalse("refresh token must not sit in AccountManager as plaintext", stored == "refresh-secret")
        assertTrue("stored value carries the wrapper prefix", RefreshTokenWrapper { key }.isWrapped(stored!!))
        assertEquals("refresh-secret", auth.getRefreshToken()?.value)
    }

    @Test
    fun `a legacy plaintext token is read once and rewritten wrapped`() {
        val accountManager = newAccountManager()
        val key = fakeKey()
        val auth = realAuth(accountManager) { key }
        // The shape a build from before wrapping left behind: plaintext in the password field.
        accountManager.addAccountExplicitly(account(), "legacy-plain-token", android.os.Bundle.EMPTY)

        assertEquals("legacy-plain-token", auth.getRefreshToken()?.value)
        val stored = accountManager.getPassword(account())
        assertNotNull(stored)
        assertTrue("first read rewrites the token wrapped", RefreshTokenWrapper { key }.isWrapped(stored!!))
        assertFalse(stored == "legacy-plain-token")
        assertEquals("legacy-plain-token", auth.getRefreshToken()?.value)
    }

    @Test
    fun `an unwrap failure clears the account and returns null instead of crashing`() {
        val accountManager = newAccountManager()
        val stored = RefreshTokenWrapper { fakeKey() }.wrap("refresh-secret")
        accountManager.addAccountExplicitly(account(), stored, android.os.Bundle.EMPTY)
        // A different key: what a restore to a new device or an invalidated key looks like.
        val auth = realAuth(accountManager) { fakeKey() }

        assertNull(auth.getRefreshToken())
        assertNull("the account is cleared so the user signs in again", accountManager.getAccountsByType(AccountConstants.ACCOUNT_TYPE).firstOrNull())
    }

    @Test
    fun `a missing key refuses to write the token plaintext and clears the account`() {
        val accountManager = newAccountManager()
        val auth = realAuth(accountManager) { throw IllegalStateException("no keystore key") }

        val error = runCatching {
            auth.addAccount("test@example.com", "uuid-1", RefreshToken("refresh-secret"), AccessToken("access"), LoginIdentity.PocketCasts)
        }.exceptionOrNull()

        assertTrue(error is au.com.shiftyjelly.pocketcasts.servers.sync.exception.RefreshTokenExpiredException)
        assertNull(accountManager.getAccountsByType(AccountConstants.ACCOUNT_TYPE).firstOrNull())
    }
}
