package au.com.shiftyjelly.pocketcasts.repositories.cloud

import au.com.shiftyjelly.pocketcasts.repositories.sync.SyncAccountManager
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

    /** The session's refresh token, or null when there is no session. */
    fun refreshToken(): String?

    /**
     * Asks the account service for a new access token, rotating the refresh token it is built from.
     * Returns the replacement, or null when the session cannot be renewed (signed out, refresh
     * token refused) — the caller then fails closed rather than reusing the refused token.
     */
    suspend fun refreshAccessToken(): String?

    /** Drops the session's tokens because the server refused them. */
    suspend fun invalidate()
}

/** The account session, as [SyncAccountManager] holds it. */
@Singleton
class SyncAccountTokenProviding @Inject constructor(
    private val syncAccountManager: SyncAccountManager,
) : AurisAccountTokenProviding {
    override suspend fun accessToken(): String? = syncAccountManager.getAccessToken()?.value

    override fun refreshToken(): String? = syncAccountManager.getRefreshToken()?.value

    override suspend fun refreshAccessToken(): String? = try {
        syncAccountManager.getAccessToken()?.value
    } catch (e: Exception) {
        null
    }

    override suspend fun invalidate() {
        syncAccountManager.invalidateAccessToken()
    }
}

/**
 * The bearer every cloud call presents: the account session's own access token.
 *
 * Before this, cloud calls carried a token *exchanged* from the session's refresh token
 * (`POST /api/v1/auth/token`), which meant two credentials for one user and a second thing to keep
 * fresh. The account session is the only sign-in the app has (docs/specs/accounts.md), so it is the
 * only bearer there is.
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
) : CloudTokenProviding, AurisScopedTokenProviding {
    override suspend fun currentToken(): String? = tokens.accessToken()?.takeIf { it.isNotBlank() }

    /**
     * The token a `401` is judged against: the session's token as it is now.
     *
     * Suspending because the session has no in-process copy to peek at, and a copy would be the
     * very staleness this fence detects. `withCurrentCachedToken` is the non-suspending form the
     * old exchanged-token provider could offer; callers that can suspend must not use it.
     */
    override suspend fun currentTokenForFence(): String? = tokens.accessToken()

    override fun <T> withCurrentCachedToken(block: (String?) -> T): T =
        throw UnsupportedOperationException(
            "the account session's token cannot be read without suspending; use currentTokenForFence()",
        )

    override suspend fun refreshToken() {
        if (tokens.refreshToken() == null) return
        val fresh = tokens.refreshAccessToken()
        if (fresh.isNullOrBlank()) {
            // The session could not be renewed: drop what we hold so the next reader sees no
            // session at all rather than a token the server already refused.
            tokens.invalidate()
        }
    }
}
