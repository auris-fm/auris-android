package au.com.shiftyjelly.pocketcasts.repositories.sync

import android.accounts.Account
import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.preferences.AccountConstants
import au.com.shiftyjelly.pocketcasts.preferences.RefreshToken
import au.com.shiftyjelly.pocketcasts.servers.sync.LoginIdentity
import au.com.shiftyjelly.pocketcasts.servers.sync.TokenHandler
import kotlinx.coroutines.flow.Flow

/**
 * The only class that should use this class is the
 * [SyncManager] class. Consider using that instead of this class.
 */
interface SyncAccountManager : TokenHandler {
    override suspend fun getAccessToken(): AccessToken?
    fun addAccount(email: String, uuid: String, refreshToken: RefreshToken, accessToken: AccessToken, loginIdentity: LoginIdentity)
    fun getAccount(): Account?
    fun getEmail(): String?
    fun emailFlow(): Flow<String?>
    fun getLoginIdentity(): LoginIdentity?
    fun getRefreshToken(account: Account? = null): RefreshToken?
    fun getSignInType(account: Account): AccountConstants.SignInType
    fun getUuid(): String?
    override fun invalidateAccessToken()

    /** Drops [token] only while it is still the stored access token; a racing refresh's token stands. */
    override fun invalidateAccessToken(token: AccessToken)

    /**
     * Drops both session tokens, but only while [refreshToken] is still the stored one: a refusal
     * of a token someone already rotated away must not clear a live session.
     */
    fun invalidateSessionIfCurrent(refreshToken: RefreshToken)
    fun isLoggedIn(): Boolean
    fun peekAccessToken(account: Account): AccessToken?
    fun setAccessToken(accessToken: AccessToken)
    fun setEmail(email: String)
    fun setRefreshToken(refreshToken: RefreshToken)
    fun signOut()

    /**
     * Removes a Pocket Casts session left on the device by a previous install, returning how many.
     *
     * Its tokens cannot be renewed under the account service, so it is discarded rather than served
     * as a signed-in user. Device data — podcasts, progress, downloads — is not touched.
     */
    fun discardLegacySession(): Int
}
