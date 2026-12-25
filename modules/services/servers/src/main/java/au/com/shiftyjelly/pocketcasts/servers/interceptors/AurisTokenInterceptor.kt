package au.com.shiftyjelly.pocketcasts.servers.interceptors

import au.com.shiftyjelly.pocketcasts.preferences.AccessToken
import au.com.shiftyjelly.pocketcasts.servers.sync.TokenHandler
import au.com.shiftyjelly.pocketcasts.servers.sync.getAccessTokenBlocking
import java.net.HttpURLConnection
import okhttp3.Interceptor
import okhttp3.Request

/**
 * Attaches the account session bearer to Auris API calls only. The token's audience is fixed by
 * the origin list the build carries; it must not follow runtime state, whatever could set a
 * gateway override would otherwise decide who receives the credential.
 */
class AurisTokenInterceptor(
    private val tokenHandler: TokenHandler,
    aurisOrigins: List<String>,
) : Interceptor {
    private val origins = aurisOrigins.map(String::trim).filter(String::isNotEmpty)
    private val unauthenticatedEndpoints = setOf("security") // Don't attach a token to these methods because they get the token

    private fun Request.isAurisApiRequest(): Boolean = origins.any { origin -> url.toString().isAtOrigin(origin) }

    private fun buildRequestWithToken(original: Request, token: AccessToken?): Request {
        val builder = original.newBuilder()
        if (token != null) {
            builder.addHeader("Authorization", "Bearer ${token.value}")
        }
        return builder.build()
    }

    override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
        val original = chain.request()
        if (!original.isAurisApiRequest()) {
            // The account session token belongs to the Auris API. Pocket Casts hosts serve no
            // Auris account, and one token slot feeds both audiences, so only the destination
            // can keep the two apart. A network interceptor would not do: it would run again on
            // a redirect to another origin.
            return chain.proceed(original)
        }
        if (unauthenticatedEndpoints.contains(original.url.encodedPathSegments.firstOrNull())) {
            return chain.proceed(original)
        }
        val token = tokenHandler.getAccessTokenBlocking() ?: return chain.proceed(original)
        val response = chain.proceed(buildRequestWithToken(original, token))
        if (response.code != HttpURLConnection.HTTP_UNAUTHORIZED) return response
        tokenHandler.invalidateAccessToken(token)
        val newToken = tokenHandler.getAccessTokenBlocking()
        if (newToken == null || newToken.value == token.value) {
            // Nothing new came out of the refresh — the session could not be renewed. Hand back
            // the refusal rather than re-send the request without a bearer, or with the token the
            // server just refused.
            return response
        }
        response.close()
        return chain.proceed(buildRequestWithToken(original, newToken))
    }
}

/** True when this URL sits at [origin], not merely shares its prefix (`api.auris.fm.evil` is not it). */
private fun String.isAtOrigin(origin: String): Boolean = startsWith(origin) &&
    getOrNull(origin.length).let { it == null || it == '/' || it == '?' || it == '#' }
