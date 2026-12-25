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

@Singleton
open class SyncAccountManagerImpl @Inject constructor(
    private val tokenErrorNotification: TokenErrorNotification,
    private val accountManager: AccountManager,
) : TokenHandler,
    SyncAccountManager {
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
        val account = getAccount() ?: return
        val stored = getRefreshToken(account) ?: return
        if (stored.value != refreshToken.value) return // already rotated away: keep the live session
        peekAccessToken(account)?.let {
            accountManager.invalidateAuthToken(AccountConstants.ACCOUNT_TYPE, it.value)
        }
        accountManager.setPassword(account, null)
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
            // The account service issues this session, so it survives the legacy discard forever.
            putString(AccountConstants.AURIS_SESSION_KEY, "1")
        }
        val accountAdded = accountManager.addAccountExplicitly(account, refreshToken.value, userData)
        accountManager.setAuthToken(account, AccountConstants.TOKEN_TYPE, accessToken.value)

        // When the account was already added, addAccountExplicitly kept the OLD password (the
        // previous refresh token) and userdata. Writing only the sign-in type left a stale token
        // in use and — worse — an account without the Auris mark, which the next launch's legacy
        // discard would delete: a live account gone. Write everything a fresh account gets.
        if (!accountAdded) {
            LogBuffer.i(LogBuffer.TAG_BACKGROUND_TASKS, "Account already added, rewriting its credentials and marks")
            accountManager.setPassword(account, refreshToken.value)
            accountManager.setUserData(account, AccountConstants.UUID, uuid)
            accountManager.setUserData(account, AccountConstants.SIGN_IN_TYPE_KEY, AccountConstants.SignInType.Tokens.value)
            accountManager.setUserData(account, AccountConstants.LOGIN_IDENTITY, loginIdentity.key)
            accountManager.setUserData(account, AccountConstants.AURIS_SESSION_KEY, "1")
        }
    }

    /**
     * Removes Pocket Casts sessions left on the device by a previous install, returning how many.
     *
     * Every such session predates the account service: its tokens came from the Server's token
     * route, so its refresh token cannot be renewed and every call it authorizes fails. Keeping it
     * would leave the app "signed in" to nothing.
     *
     * Only accounts WITHOUT [AccountConstants.AURIS_SESSION_KEY] are removed, and the mark is
     * written when an account-service session is created. A coarser test — every account, or "the
     * first launch after upgrade" — would sign every user out on the next launch, which is a worse
     * bug than the one this fixes.
     *
     * Only the account entry is removed. Podcasts, progress and downloads live on the device and
     * are not this session's to delete.
     */
    override fun discardLegacySession(): Int {
        val legacy = accountManager.getAccountsByType(AccountConstants.ACCOUNT_TYPE)
            .filter { accountManager.getUserData(it, AccountConstants.AURIS_SESSION_KEY) == null }
        var removed = 0
        legacy.forEach { account ->
            if (accountManager.removeAccountExplicitly(account)) removed++
        }
        if (removed > 0) {
            LogBuffer.i(
                LogBuffer.TAG_BACKGROUND_TASKS,
                "Discarded $removed Pocket Casts session(s): the account service replaced them. Local data untouched.",
            )
        }
        return removed
    }

    override fun signOut() {
        accountManager.getAccountsByType(AccountConstants.ACCOUNT_TYPE).forEach { account ->
            accountManager.removeAccountExplicitly(account)
        }
    }

    override fun setRefreshToken(refreshToken: RefreshToken) {
        val account = getAccount() ?: return
        accountManager.setPassword(account, refreshToken.value)
        accountManager.setUserData(account, AccountConstants.SIGN_IN_TYPE_KEY, AccountConstants.SignInType.Tokens.value)
    }

    override fun setAccessToken(accessToken: AccessToken) {
        val account = getAccount() ?: return
        accountManager.setAuthToken(account, AccountConstants.TOKEN_TYPE, accessToken.value)
    }

    override fun getRefreshToken(account: Account?): RefreshToken? = (account ?: getAccount())?.let {
        val refreshToken = accountManager.getPassword(it)
        if (refreshToken != null && refreshToken.isNotEmpty()) {
            RefreshToken(refreshToken)
        } else {
            null
        }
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
