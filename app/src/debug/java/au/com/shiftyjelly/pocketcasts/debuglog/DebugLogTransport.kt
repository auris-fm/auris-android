package au.com.shiftyjelly.pocketcasts.debuglog

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * The one network touch point, kept behind an interface so the uploader's policy is tested
 * without a socket. The route path lives here and NOWHERE else in main, so the release
 * dex check (`release-artifact-debuglog-guard`) is the compile-time exclusion proof.
 */
interface DebugLogTransport {
    /** POSTs [body] with [bearerToken]; returns the status code, throws on transport failure. */
    @Throws(IOException::class)
    fun post(body: String, bearerToken: String): Int
}

class HttpDebugLogTransport(
    private val baseUrl: String,
) : DebugLogTransport {

    override fun post(body: String, bearerToken: String): Int {
        val connection = URL(baseUrl + ROUTE).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("Authorization", "Bearer $bearerToken")
            connection.setRequestProperty("Content-Type", "application/json")
            val bytes = body.toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            return connection.responseCode
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        /** Kept in ONE place: the release artifact must not contain this string. */
        const val ROUTE = "/api/v1/debug/logs"

        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 15_000
    }
}
