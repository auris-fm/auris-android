package au.com.shiftyjelly.pocketcasts.repositories.sync

import android.accounts.Account
import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.servers.sync.SyncServiceManager
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import retrofit2.HttpException

/**
 * How a renewal attempt ended. [Refused] and [Unavailable] both leave the caller with no token to
 * use; only [Refused] says the credential itself is no good, and it is the only outcome that
 * clears anything.
 */
sealed interface SessionRenewal {
    /** A fresh access token, either minted here or completed by a refresh that raced us. */
    data class Renewed(val accessToken: AccessToken) : SessionRenewal

    /** The service refused the refresh token: the session's credentials were cleared. */
    object Refused : SessionRenewal

    /** The service did not answer (offline, `5xx`, `408`, `429`, a parse failure). The session stands. */
    data class Unavailable(val cause: Exception?) : SessionRenewal
}

/**
 * The one refresher every token path goes through.
 *
 * The account service rotates the refresh token on every `/refresh`, so two refreshes spending
 * the same stored token means the second is a replay — and the service answers a replay by
 * revoking the whole chain, signing the user out (docs/specs/accounts.md#tokens).
 *
 * The rule: at most one `/refresh` per observed token. The caller hands in the access token it
 * saw when it decided the token was stale (null when it read none), and inside the lock a stored
 * token that differs from that — including any stored token when the caller observed none — means
 * a refresh already happened, and the caller gets the stored one.
 *
 * Refusal is decided in exactly one place: a `401` from `/refresh`. On a refusal the two tokens
 * are dropped only if they are still the ones the request carried (compare-and-drop), so a
 * refusal of a token someone has already replaced cannot clear a live session.
 */
@Singleton
class AurisSessionRefresher @Inject constructor(
    private val syncAccountManager: SyncAccountManager,
    private val syncServiceManager: SyncServiceManager,
    private val termsAcceptanceGate: TermsSessionFeeding,
) {
    private val mutex = Mutex()

    /**
     * Returns a usable access token, spending at most one `/refresh` per [observedAccessToken].
     *
     * [observedAccessToken] is what the caller saw before deciding it was stale; null when the
     * caller read none. Suspending: concurrent callers queue, and every one after the first finds
     * the fresh token already stored and skips the network.
     */
    suspend fun renew(observedAccessToken: AccessToken?): SessionRenewal = mutex.withLock {
        val account = syncAccountManager.getAccount() ?: return@withLock SessionRenewal.Refused
        val stored = syncAccountManager.peekAccessToken(account)
        if (stored != null && stored.value != observedAccessToken?.value) {
            // Someone else refreshed while this caller was queueing — or the caller observed no
            // token at all, which is how the AccountManager authenticator arrives after an
            // invalidate. Either way the stored token is not the one this caller saw, so it is
            // fresh relative to the caller: hand it over instead of spending another rotation.
            return@withLock SessionRenewal.Renewed(stored)
        }
        val refreshToken = syncAccountManager.getRefreshToken(account)
            ?: return@withLock SessionRenewal.Refused
        try {
            // A rotation: the answer's refresh token must be stored before the new access token
            // is used, or a crash in between leaves a spent token marked current.
            val session = syncServiceManager.aurisRefresh(refreshToken)
            syncAccountManager.setRefreshToken(session.refreshToken)
            syncAccountManager.setAccessToken(session.accessToken)
            // A refresh is also a terms answer: the notice follows the session, wherever it
            // came from, so a version change reaches an already-signed-in account here.
            termsAcceptanceGate.updateFromSession(session.account)
            SessionRenewal.Renewed(session.accessToken)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpException) {
            if (e.code() == REFRESH_REFUSED) {
                syncAccountManager.invalidateSessionIfCurrent(refreshToken)
                SessionRenewal.Refused
            } else {
                SessionRenewal.Unavailable(e)
            }
        } catch (e: Exception) {
            SessionRenewal.Unavailable(e)
        }
    }

    /**
     * Commit the access token a `POST /api/v1/account/terms` answer carried, under the same lock
     * renewals take and only onto the account the call started from: a sign-out or account switch
     * that happened while the call was in flight must not have the old account's token land on the
     * new session. Returns whether the token was stored.
     */
    suspend fun commitAcceptedTerms(startedAccount: Account?, accessToken: AccessToken): Boolean = mutex.withLock {
        if (startedAccount == null || syncAccountManager.getAccount() != startedAccount) return@withLock false
        syncAccountManager.setAccessToken(accessToken)
        true
    }

    private companion object {
        /**
         * The only answer that says the refresh token itself is no good. The 4xx range would also
         * catch `408` and `429`, which say the service did not answer this time — ending the
         * session on those would sign a user out for hitting a rate limit.
         */
        const val REFRESH_REFUSED = 401
    }
}
