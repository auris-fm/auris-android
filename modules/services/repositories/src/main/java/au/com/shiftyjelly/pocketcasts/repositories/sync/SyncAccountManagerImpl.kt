package au.com.shiftyjelly.pocketcasts.repositories.sync

import android.accounts.Account
import android.accounts.AccountManager
import android.accounts.AccountManagerFuture
import android.accounts.NetworkErrorException
import android.accounts.OnAccountsUpdateListener
import android.content.Intent
import android.os.Bundle
import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.AccountConstants
import au.com.shiftyjelly.pocketcasts.preferences.RefreshToken
import au.com.shiftyjelly.pocketcasts.servers.sync.LoginIdentity
import au.com.shiftyjelly.pocketcasts.servers.sync.TokenHandler
import au.com.shiftyjelly.pocketcasts.servers.sync.exception.RefreshTokenExpiredException
import au.com.shiftyjelly.pocketcasts.utils.extensions.findParcelable
import au.com.shiftyjelly.pocketcasts.utils.log.LogBuffer
import com.automattic.eventhorizon.SignInSourceType
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import timber.log.Timber

@Singleton
open class SyncAccountManagerImpl @Inject constructor(
    private val tokenErrorNotification: TokenErrorNotification,
    private val accountManager: AccountManager,
    private val refreshTokenWrapper: RefreshTokenWrapper,
) : TokenHandler,
    SyncAccountManager {
    private val refreshTokenLock = Any()

    override fun getAccount(): Account? {
        return accountManager.getAccountsByType(AccountConstants.ACCOUNT_TYPE).firstOrNull()
    }

    override fun isLoggedIn(): Boolean {
        return getAccount() != null
    }

    override fun getEmail(): String? {
        return getAccount()?.name
    }

    override fun emailFlow() = callbackFlow<String?> {
        val listener = object : OnAccountsUpdateListener {
            override fun onAccountsUpdated(accounts: Array<out Account>?) {
                val email = accounts?.find { it.type == AccountConstants.ACCOUNT_TYPE }?.name
                trySend(email)
            }
        }
        trySend(getEmail())
        try {
            accountManager.addOnAccountsUpdatedListener(listener, null, true)
        } catch (e: Exception) {
            // AccountManager stores the listener before the calls that can throw, so it stays registered unless we remove it here
            accountManager.removeOnAccountsUpdatedListener(listener)
            throw e
        }
        awaitClose {
            accountManager.removeOnAccountsUpdatedListener(listener)
        }
    }

    override fun getUuid(): String? = getAccount()?.let { account ->
        accountManager.getUserData(account, AccountConstants.UUID)
    }

    override fun getLoginIdentity(): LoginIdentity? {
        val account = getAccount() ?: return null
        val loginIdentity = accountManager.getUserData(account, AccountConstants.LOGIN_IDENTITY)
        return LoginIdentity.valueOf(loginIdentity) ?: LoginIdentity.PocketCasts
    }

    override fun peekAccessToken(account: Account): AccessToken? = accountManager.peekAuthToken(account, AccountConstants.TOKEN_TYPE)?.let {
        if (it.isNotEmpty()) {
            AccessToken(it)
        } else {
            null
        }
    }

    override suspend fun getAccessToken(): AccessToken? {
        val account = getAccount() ?: return null
        return withContext(Dispatchers.IO) {
            try {
                val resultFuture: AccountManagerFuture<Bundle> = accountManager.getAuthToken(
                    account,
                    AccountConstants.TOKEN_TYPE,
                    Bundle(),
                    false,
                    null,
                    null,
                )
                val bundle: Bundle = resultFuture.result // This call will block until the result is available.
                val token = bundle.getString(AccountManager.KEY_AUTHTOKEN)
                // Token failed to refresh
                if (token == null) {
                    val intent = bundle.findParcelable<Intent>(AccountManager.KEY_INTENT)
                    if (intent == null) {
                        throw NetworkErrorException()
                    } else {
                        tokenErrorNotification.show(intent)
                        throw RefreshTokenExpiredException()
                    }
                } else {
                    AccessToken(token)
                }
            } catch (e: RefreshTokenExpiredException) {
                LogBuffer.i(LogBuffer.TAG_BACKGROUND_TASKS, "Could not get token because the refresh token has expired")
                throw e
            } catch (e: Exception) {
                LogBuffer.e(LogBuffer.TAG_BACKGROUND_TASKS, e, "Could not get token")
                throw e // Rethrow the exception so it carries on
            }
        }
    }

    override fun invalidateAccessToken() {
        val account = getAccount() ?: return
        val accessToken = peekAccessToken(account) ?: return
        accountManager.invalidateAuthToken(AccountConstants.ACCOUNT_TYPE, accessToken.value)
    }

    override fun invalidateAccessToken(token: AccessToken) {
        val account = getAccount() ?: return
        // Compare-and-drop: only the token that got the 401 goes. A refresh that raced this call
        // has already replaced the stored one, and dropping that would discard a live credential.
        if (peekAccessToken(account)?.value != token.value) return
        accountManager.invalidateAuthToken(AccountConstants.ACCOUNT_TYPE, token.value)
    }

    override fun invalidateSessionIfCurrent(refreshToken: RefreshToken) {
        // The compare-and-clear runs under the same lock as the other two password writers, so a
        // migration rewrite cannot land between the compare and the clear and put the refused
        // token back.
        synchronized(refreshTokenLock) {
            val account = getAccount() ?: return
            val stored = getRefreshToken(account) ?: return
            if (stored.value != refreshToken.value) return // already rotated away: keep the live session
            peekAccessToken(account)?.let {
                accountManager.invalidateAuthToken(AccountConstants.ACCOUNT_TYPE, it.value)
            }
            accountManager.setPassword(account, null)
        }
    }

    override fun getSignInType(account: Account): AccountConstants.SignInType {
        return AccountConstants.SignInType.fromString(accountManager.getUserData(account, AccountConstants.SIGN_IN_TYPE_KEY))
    }

    override fun addAccount(email: String, uuid: String, refreshToken: RefreshToken, accessToken: AccessToken, loginIdentity: LoginIdentity) {
        val account = Account(email, AccountConstants.ACCOUNT_TYPE)
        val userData = Bundle().apply {
            putString(AccountConstants.UUID, uuid)
            putString(
                AccountConstants.SIGN_IN_TYPE_KEY,
                AccountConstants.SignInType.Tokens.value,
            )
            putString(AccountConstants.LOGIN_IDENTITY, loginIdentity.key)
        }
        val wrapped = wrapOnWrite(refreshToken.value)
        val accountAdded = accountManager.addAccountExplicitly(account, wrapped, userData)
        accountManager.setAuthToken(account, AccountConstants.TOKEN_TYPE, accessToken.value)

        // When the account was already added, addAccountExplicitly kept the OLD password (the
        // previous refresh token) and userdata. Write everything a fresh account gets.
        if (!accountAdded) {
            LogBuffer.i(LogBuffer.TAG_BACKGROUND_TASKS, "Account already added, rewriting its credentials and marks")
            synchronized(refreshTokenLock) {
                accountManager.setPassword(account, wrapped)
            }
            accountManager.setUserData(account, AccountConstants.UUID, uuid)
            accountManager.setUserData(account, AccountConstants.SIGN_IN_TYPE_KEY, AccountConstants.SignInType.Tokens.value)
            accountManager.setUserData(account, AccountConstants.LOGIN_IDENTITY, loginIdentity.key)
        }
    }

    override fun signOut() {
        accountManager.getAccountsByType(AccountConstants.ACCOUNT_TYPE).forEach { account ->
            accountManager.removeAccountExplicitly(account)
        }
    }

    override fun setRefreshToken(refreshToken: RefreshToken) {
        val account = getAccount() ?: return
        val wrapped = wrapOnWrite(refreshToken.value)
        synchronized(refreshTokenLock) {
            accountManager.setPassword(account, wrapped)
        }
        accountManager.setUserData(account, AccountConstants.SIGN_IN_TYPE_KEY, AccountConstants.SignInType.Tokens.value)
    }

    override fun setAccessToken(accessToken: AccessToken) {
        val account = getAccount() ?: return
        accountManager.setAuthToken(account, AccountConstants.TOKEN_TYPE, accessToken.value)
    }

    override fun getRefreshToken(account: Account?): RefreshToken? {
        val target = account ?: getAccount() ?: return null
        // The read-migrate-write runs under one lock, and setRefreshToken writes under the same
        // one: a refresh landing between a legacy read and its rewrite must not be overwritten
        // with the older token.
        synchronized(refreshTokenLock) {
            val stored = accountManager.getPassword(target)
            if (stored.isNullOrEmpty()) return null
            if (refreshTokenWrapper.isLegacyPlaintext(stored)) {
                // Stored by a build from before wrapping: read it once and rewrite it wrapped so a
                // further read cannot fall back to plaintext. A failed rewrite still returns the
                // token (the account still works); it is retried on the next read, and logged so a
                // token that stays plaintext is diagnosable from the field.
                runCatching { accountManager.setPassword(target, refreshTokenWrapper.wrap(stored)) }
                    .onFailure { Timber.w(it, "[SyncAccountManager] legacy refresh token could not be rewritten wrapped; will retry on the next read") }
                return RefreshToken(stored)
            }
            return try {
                RefreshToken(refreshTokenWrapper.unwrap(stored))
            } catch (e: RefreshTokenWrapper.PermanentFailure) {
                // The token can never be unwrapped again (a different key, a corrupt value). The
                // existing expired-token path (fetchAccessToken's RefreshTokenExpiredException ->
                // sign-in intent / notification / signOut) signs the user out; returning null is
                // all this read does.
                Timber.w(e, "[SyncAccountManager] refresh token can no longer be unwrapped; sign-in required")
                null
            } catch (e: RefreshTokenWrapper.TransientFailure) {
                // A busy Keystore or a provider error: this is not a missing token. Rethrow so the
                // caller fails as an ordinary error and retries, rather than turning null into the
                // expired-token sign-out path.
                Timber.w(e, "[SyncAccountManager] refresh token could not be unwrapped now; will retry")
                throw e
            }
        }
    }

    /**
     * Wraps the token for a write. A Keystore failure means the token cannot be protected: it is
     * NOT written in plaintext, and the failure surfaces as an ordinary error so a sign-in path
     * ends as a failed sign-in (never a crash, never a spurious "sign in again" notification
     * during the sign-in itself).
     *
     * A transient failure (a busy Keystore) is retried a bounded number of times with a short
     * backoff before giving up, because after a rotation the server has already spent the old
     * refresh token: a token not stored is a session ended on its next renewal. When the retries
     * are spent, the failure is rethrown as [RefreshTokenWrapper.TransientFailure] so a caller can
     * tell a retryable write failure from a permanent one.
     */
    private fun wrapOnWrite(token: String): String = try {
        wrapWithRetry(token)
    } catch (e: RefreshTokenWrapper.TransientFailure) {
        Timber.w(e, "[SyncAccountManager] refresh token could not be wrapped; refusing to write it plaintext")
        throw e
    } catch (e: Exception) {
        Timber.w(e, "[SyncAccountManager] refresh token could not be wrapped; refusing to write it plaintext")
        throw IllegalStateException("Could not protect the refresh token", e)
    }

    private fun wrapWithRetry(token: String): String {
        var attempt = 1
        while (true) {
            try {
                return refreshTokenWrapper.wrap(token)
            } catch (e: RefreshTokenWrapper.TransientFailure) {
                if (attempt >= WRAP_ATTEMPTS) throw e
                Thread.sleep(WRAP_RETRY_BACKOFF_MS * attempt)
                attempt++
            }
        }
    }

    private companion object {
        /** How many times a wrap is attempted before a transient Keystore failure is reported. */
        const val WRAP_ATTEMPTS = 3

        /** The first backoff; each retry waits this much longer than the one before it. */
        const val WRAP_RETRY_BACKOFF_MS = 100L
    }

    override fun setEmail(email: String) {
        val account = getAccount() ?: return
        accountManager.renameAccount(account, email, null, null)
    }
}

sealed class SignInSource {
    sealed class UserInitiated(val analyticsValue: SignInSourceType) : SignInSource() {
        object SignInViewModel : UserInitiated(SignInSourceType.SignInViewModel)
        object Onboarding : UserInitiated(SignInSourceType.Onboarding)
        object Watch : UserInitiated(SignInSourceType.Watch)
    }
    object WatchPhoneSync : SignInSource()
}
