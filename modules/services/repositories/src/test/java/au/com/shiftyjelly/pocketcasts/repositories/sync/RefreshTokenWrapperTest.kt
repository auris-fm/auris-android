package au.com.shiftyjelly.pocketcasts.repositories.sync

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
import android.os.Bundle
import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.AccountConstants
import au.com.shiftyjelly.pocketcasts.preferences.RefreshToken
import au.com.shiftyjelly.pocketcasts.servers.sync.LoginIdentity
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.security.KeyStoreException
import java.security.UnrecoverableKeyException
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
 * on read. These tests pin the promises: a wrapped round-trip, a legacy plaintext token migrated
 * on first read, a permanent unwrap failure returning null (the existing expired-token path
 * signs the user out), a transient failure leaving the stored value alone, the key created once,
 * and a failed write never falling back to plaintext.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class RefreshTokenWrapperTest {

    private val context: Context = RuntimeEnvironment.getApplication()

    private val callsForBlock = AtomicInteger()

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

    private fun signIn(auth: SyncAccountManagerImpl, token: String = "refresh-secret") {
        auth.addAccount("test@example.com", "uuid-1", RefreshToken(token), AccessToken("access"), LoginIdentity.PocketCasts)
    }

    @Test
    fun `a wrapped token round-trips and is not stored plaintext`() {
        val accountManager = newAccountManager()
        val key = fakeKey()
        val auth = realAuth(accountManager) { key }
        signIn(auth)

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
        accountManager.addAccountExplicitly(account(), "legacy-plain-token", Bundle.EMPTY)

        assertEquals("legacy-plain-token", auth.getRefreshToken()?.value)
        val stored = accountManager.getPassword(account())
        assertNotNull(stored)
        assertTrue("first read rewrites the token wrapped", RefreshTokenWrapper { key }.isWrapped(stored!!))
        assertFalse(stored == "legacy-plain-token")
        assertEquals("legacy-plain-token", auth.getRefreshToken()?.value)
    }

    @Test
    fun `a permanent unwrap failure returns null without clearing or notifying`() {
        val accountManager = newAccountManager()
        val stored = RefreshTokenWrapper { fakeKey() }.wrap("refresh-secret")
        accountManager.addAccountExplicitly(account(), stored, Bundle.EMPTY)
        // A different key: a bad tag, the permanent case.
        val auth = realAuth(accountManager) { fakeKey() }

        assertNull(auth.getRefreshToken())
        assertNotNull(
            "a permanent failure leaves the sign-out to the expired-token path",
            accountManager.getAccountsByType(AccountConstants.ACCOUNT_TYPE).firstOrNull(),
        )
        assertEquals("the stored value is left as it was", stored, accountManager.getPassword(account()))
    }

    @Test
    fun `a transient unwrap failure is rethrown and leaves the stored value alone`() {
        val accountManager = newAccountManager()
        val key = fakeKey()
        val auth = realAuth(accountManager) { key }
        signIn(auth)
        val stored = accountManager.getPassword(account())

        val busy = SyncAccountManagerImpl(
            tokenErrorNotification = TokenErrorNotification(mock(), context),
            accountManager = accountManager,
            refreshTokenWrapper = RefreshTokenWrapper { throw IllegalStateException("Keystore busy") },
        )

        val error = runCatching { busy.getRefreshToken() }.exceptionOrNull()
        assertTrue(
            "a transient failure is retryable, not a missing token",
            error is RefreshTokenWrapper.TransientFailure,
        )
        assertEquals("a transient failure does not touch the stored value", stored, accountManager.getPassword(account()))
        assertNotNull(accountManager.getAccountsByType(AccountConstants.ACCOUNT_TYPE).firstOrNull())
        // The next read with a working Keystore succeeds.
        assertEquals("refresh-secret", auth.getRefreshToken()?.value)
    }

    @Test
    fun `a key store that cannot be read right now is transient, not permanent`() {
        val wrapper = RefreshTokenWrapper { throw KeyStoreException("keystore busy") }
        val stored = RefreshTokenWrapper { fakeKey() }.wrap("refresh-secret")
        val error = runCatching { wrapper.unwrap(stored) }.exceptionOrNull()
        assertTrue(error is RefreshTokenWrapper.TransientFailure)
    }

    @Test
    fun `an unrecoverable key is permanent`() {
        val wrapper = RefreshTokenWrapper { throw UnrecoverableKeyException("key gone") }
        val stored = RefreshTokenWrapper { fakeKey() }.wrap("refresh-secret")
        val error = runCatching { wrapper.unwrap(stored) }.exceptionOrNull()
        assertTrue(error is RefreshTokenWrapper.PermanentFailure)
    }

    @Test
    fun `the key is created once however many threads read`() {
        val calls = AtomicInteger()
        val key = fakeKey()
        val holder = RefreshTokenWrapper.KeystoreKey {
            calls.incrementAndGet()
            key
        }
        val wrapper = RefreshTokenWrapper { holder() }
        val stored = wrapper.wrap("refresh-secret")
        val threads = (1..8).map {
            Thread { repeat(50) { assertEquals("refresh-secret", wrapper.unwrap(stored)) } }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals("the key is created exactly once across all threads", 1, calls.get())
    }

    @Test
    fun `a refresh landing during the migration is not overwritten by the old token`() {
        val accountManager = newAccountManager()
        val key = fakeKey()
        // The migration's wrap blocks until the concurrent writer is BLOCKED on the same lock:
        // that is the proof the two share one monitor, and the newer token then wins.
        val writerBlocked = CountDownLatch(1)
        val authRef = java.util.concurrent.atomic.AtomicReference<SyncAccountManagerImpl>()
        val writer = Thread { authRef.get().setRefreshToken(RefreshToken("newer-token")) }
        val blockingKeyProvider = {
            val first = callsForBlock.compareAndSet(0, 1)
            if (first) {
                writer.start()
                var waited = 0L
                while (writer.state != Thread.State.BLOCKED && waited < 5_000) {
                    Thread.sleep(10)
                    waited += 10
                }
                if (writer.state == Thread.State.BLOCKED) writerBlocked.countDown()
            }
            key
        }
        val authLike = SyncAccountManagerImpl(
            tokenErrorNotification = TokenErrorNotification(mock(), context),
            accountManager = accountManager,
            refreshTokenWrapper = RefreshTokenWrapper(blockingKeyProvider),
        )
        authRef.set(authLike)
        accountManager.addAccountExplicitly(account(), "legacy-plain-token", Bundle.EMPTY)

        assertEquals("legacy-plain-token", authLike.getRefreshToken()?.value)
        assertTrue("the writer was blocked on the same lock during the migration", writerBlocked.await(5, TimeUnit.SECONDS))
        writer.join()
        assertEquals("newer-token", authLike.getRefreshToken()?.value)
    }

    @Test
    fun `a failed wrap refuses to write plaintext and leaves an existing account alone`() {
        val accountManager = newAccountManager()
        val key = fakeKey()
        val auth = realAuth(accountManager) { key }
        signIn(auth, "old-token")
        val storedBefore = accountManager.getPassword(account())

        val broken = SyncAccountManagerImpl(
            tokenErrorNotification = TokenErrorNotification(mock(), context),
            accountManager = accountManager,
            refreshTokenWrapper = RefreshTokenWrapper { throw IllegalStateException("no keystore key") },
        )
        val error = runCatching { broken.setRefreshToken(RefreshToken("new-token")) }.exceptionOrNull()

        assertTrue("the write fails as an ordinary error, not a sign-out", error is IllegalStateException)
        assertEquals("the old wrapped token is untouched", storedBefore, accountManager.getPassword(account()))
        assertEquals("refresh-secret becomes old-token after the sign-in", "old-token", auth.getRefreshToken()?.value)
    }

    @Test
    fun `a failed wrap on sign-in fails the sign-in without leaving an account`() {
        val accountManager = newAccountManager()
        val broken = realAuth(accountManager) { throw IllegalStateException("no keystore key") }

        val error = runCatching { signIn(broken) }.exceptionOrNull()

        assertTrue(error is IllegalStateException)
        assertNull("no half-written account", accountManager.getAccountsByType(AccountConstants.ACCOUNT_TYPE).firstOrNull())
    }
}
