package au.com.shiftyjelly.pocketcasts.repositories.cloud

import javax.inject.Singleton

/**
 * Supplies the bearer token for every cloud call.
 *
 * The account session implements this: the one credential any cloud call presents.
 *
 * Contract: returns null when no usable token exists (missing identity or a
 * token known to be expired/revoked). Callers must fail closed — never dial
 * without a token.
 */
interface CloudTokenProviding {
    suspend fun currentToken(): String?

    /**
     * Ensures the next [currentToken] returns a replacement, ignoring a still-fresh cache.
     *
     * Called after a `401` from the cloud route, where the cached token is known to be bad rather
     * than merely old. It returns nothing on purpose: callers read [currentToken] again, so returning
     * the value here would invite a caller to use it and bypass any provider-specific caching.
     *
     * A provider that cannot mint a replacement leaves this doing nothing, which is honest — the
     * caller then sends one identical request and gives up rather than pretending it recovered.
     */
    suspend fun refreshToken() {
        currentToken()
    }
}


/**
 * A fixed identity token, for callers handed a user id rather than the identity seam.
 *
 * Its caller is `CloudPrefetchClient`, which posts playback-start context hints and does not retry a
 * 401 at all — so the fact that this provider cannot mint a replacement costs it nothing: the
 * interface's default `refreshToken` re-reads the same value, and nobody is waiting on a different
 * one. It is here rather than nested in a client so a caller that wants it does not have to reach
 * through one.
 */
internal class CloudFixedTokenProvider(private val token: String) : CloudTokenProviding {
    override suspend fun currentToken(): String? = token.takeIf { it.isNotBlank() }
}
