package au.com.shiftyjelly.pocketcasts.repositories.cloud

import android.accounts.AuthenticatorException
import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.repositories.sync.AurisSessionRefresher
import au.com.shiftyjelly.pocketcasts.repositories.sync.RefreshTokenWrapper
import au.com.shiftyjelly.pocketcasts.repositories.sync.SessionRenewal
import au.com.shiftyjelly.pocketcasts.repositories.sync.SyncAccountManager
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What the cloud side needs from the account session: the current access token, and a way to ask
 * for a replacement.
 *
 * Split from [SyncAccountManager] so the cloud code depends on the two things it uses rather than
 * on the whole account authority, and so the bearer's behaviour is testable without an Android
 * account in the way.
 */
interface AurisAccountTokenProviding {
    /** The session's access token, or null when there is no session. */
    suspend fun accessToken(): String?

    /** The stored access token read with no network and no refresh: what a fence compares against. */
    fun peekAccessToken(): String?

    /** The session's refresh token, or null when there is no session. */
    fun refreshToken(): String?

    /**
     * Renews the session through the single refresher, rotating the refresh token at most once per
     * [observedAccessToken]. Returns the replacement, or null when the session cannot be renewed
     * (signed out, refresh token refused, service unreachable) — the caller fails closed rather
     * than reusing what it holds. A refusal also clears the session's tokens inside the refresher;
     * an outage changes nothing, so the session survives it.
     */
    suspend fun refreshAccessToken(observedAccessToken: String?): String?
}

/** The account session, as [SyncAccountManager] holds it. */
@Singleton
class SyncAccountTokenProviding @Inject constructor(
    private val syncAccountManager: SyncAccountManager,
    private val sessionRefresher: AurisSessionRefresher,
) : AurisAccountTokenProviding {
    override suspend fun accessToken(): String? = syncAccountManager.getAccessToken()?.value

    override fun peekAccessToken(): String? = syncAccountManager.getAccount()?.let(syncAccountManager::peekAccessToken)?.value

    override fun refreshToken(): String? = syncAccountManager.getRefreshToken()?.value

    /**
     * Renews through the single refresher: the lock, the raced-refresh early return and the one
     * refusal decision (401 on /refresh) live there.
     */
    override suspend fun refreshAccessToken(observedAccessToken: String?): String? {
        val observed = observedAccessToken?.let(::AccessToken)
        return when (val outcome = sessionRefresher.renew(observed)) {
            is SessionRenewal.Renewed -> outcome.accessToken.value
            is SessionRenewal.Refused, is SessionRenewal.Unavailable -> null
        }
    }
}

/**
 * The bearer every cloud call presents: the account session's own access token. The account
 * session is the only sign-in the app has (docs/specs/accounts.md), so it is the only bearer
 * there is.
 *
 * Two rules, both pinned by tests:
 * - **No session, no bearer.** A null or blank token is returned as null so the caller fails closed;
 *   inventing an identity (`user_<uuid>`) is what the legacy path did and it cannot be verified by
 *   the Auris routes.
 * - **A refusal is a refresh, not an exchange.** [refreshToken] asks the account service once,
 *   rotating the refresh token as it goes. It returns nothing: callers re-read [currentToken], so a
 *   caller cannot accidentally use a value the provider might later invalidate.
 */
@Singleton
class AurisAccountSessionTokenProvider @Inject constructor(
    private val tokens: AurisAccountTokenProviding,
) : CloudTokenProviding,
    AurisScopedTokenProviding {
    override suspend fun currentToken(): String? = try {
        tokens.accessToken()?.takeIf { it.isNotBlank() }
    } catch (e: RefreshTokenWrapper.TransientFailure) {
        // A busy Keystore is not "no session": it is "the session cannot be read now". Either way
        // the caller gets no bearer and fails closed, exactly as it does for no token.
        null
    } catch (e: IOException) {
        // The token is read through AccountManager's authenticator, which hands a busy-Keystore
        // (or other) failure back as an IOException on its future. That is the same "cannot be
        // read now" as above: fail closed, do not throw into a caller that only wants a bearer.
        null
    } catch (e: AuthenticatorException) {
        // The authenticator failed to answer. Same fail-closed answer: no bearer.
        null
    }

    /**
     * The token a `401` is judged against: the session's token as it is stored, read with no
     * network and no refresh. A stored copy cannot be the staleness this fence detects — it is
     * what the request actually carried — and it cannot throw a network error into a caller that
     * is only deciding whether its credential was refused.
     */
    override suspend fun currentTokenForFence(): String? = tokens.peekAccessToken()

    /**
     * The refusal decision lives in the refresher: a `401` from the refresh route cleared the
     * tokens inside it, and anything else — offline, a timeout, a `5xx` — is the service not
     * having answered, so the session stands. Nothing is dropped here.
     */
    override suspend fun refreshToken() {
        try {
            if (tokens.refreshToken() == null) return
            tokens.refreshAccessToken(tokens.peekAccessToken())
        } catch (e: RefreshTokenWrapper.TransientFailure) {
            // "Cannot renew now" is not a refusal and not a missing session: nothing is dropped,
            // and the caller re-reads the (unchanged) token and reports the request unavailable.
            return
        }
    }
}
