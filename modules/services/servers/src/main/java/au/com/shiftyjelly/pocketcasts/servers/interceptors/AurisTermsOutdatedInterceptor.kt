package au.com.shiftyjelly.pocketcasts.servers.interceptors

import au.com.shiftyjelly.pocketcasts.servers.toClientInterceptor
import java.net.HttpURLConnection
import okhttp3.Interceptor
import okhttp3.Response

/**
 * The app-side watcher for the server's 403 terms_outdated answer (docs/specs/accounts.md#accounts):
 * any signed-in Auris request can draw it, not only the upload path this PR's uploader covers, so
 * a sync or a cloud-assistant REST call answers it too. On the code the interceptor signals the
 * terms hold — which starts the hold and raises the updated-terms notice — and hands the response
 * on unchanged: each caller keeps its own handling of the refusal.
 *
 * Runs AFTER [AurisTokenInterceptor] on the same client, so a request that reaches this point was
 * carrying the account session bearer.
 */
class AurisTermsOutdatedInterceptor(
    private val onTermsOutdated: () -> Unit,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        if (response.code != HttpURLConnection.HTTP_FORBIDDEN) return response
        // peekBody: the response stays fully readable by its real consumer; the buffered copy is
        // what is searched. A body that is not parseable text simply never matches.
        val peeked = response.peekBody(MAX_PEEK_BYTES).string()
        if (TERMS_OUTDATED in peeked) onTermsOutdated()
        return response
    }

    companion object {
        /** The server's answer is a short JSON error object; this is generous. */
        private const val MAX_PEEK_BYTES = 64L * 1024L
        private const val TERMS_OUTDATED = "terms_outdated"

        fun asClientInterceptor(onTermsOutdated: () -> Unit) = AurisTermsOutdatedInterceptor(onTermsOutdated).toClientInterceptor()
    }
}
