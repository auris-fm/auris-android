package au.com.shiftyjelly.pocketcasts.repositories.cloud

interface AurisScopedTokenProviding : CloudTokenProviding {
    /**
     * The token a `401` is judged against: read at the moment the rejection is handled, not
     * remembered from when the request was sent.
     *
     * Suspending, because the account session's token has no in-process copy to peek at, and a
     * cached copy would be the exact staleness this fence exists to detect. A caller comparing
     * this with the bearer its request carried learns whether the rejection still speaks about the
     * session the user holds now.
     */
    suspend fun currentTokenForFence(): String?

    /**
     * Obtains a replacement after a `401`, re-declared here without the default body
     * [CloudTokenProviding] gives it.
     *
     * The inherited default simply re-reads [currentToken], which is a no-op for an implementation
     * that caches. That is fine where a `401` merely means "try again", and wrong here: this fence
     * uses the resulting token to decide whether a rejection still speaks about the session the
     * user holds, so a provider that silently does nothing makes a dead credential look alive and
     * every 401 commit. Requiring the override means a test double cannot observe a renewal that
     * never happened -- the trap this interface previously set.
     */
    override suspend fun refreshToken()
}

/** The account session credential the app already holds at login. */
interface AurisAccountCredentialProviding {
    /**
     * Synchronous by contract: the backing credential is local device state
     * (the account session's refresh token), not a fetch. A synchronous read is
     * what lets the token cache answer identity questions without a coroutine,
     * which is what makes a fail-closed non-suspending cache read possible.
     */
    fun credential(): String?
}

/**
 * Compare credentials by digest so the cache does not retain a second copy of
 * the secret in order to notice that the account changed.
 */
private fun credentialDigest(credential: String): String = java.security.MessageDigest.getInstance("SHA-256")
    .digest(credential.toByteArray())
    .joinToString(separator = "") { byte -> "%02x".format(byte) }
