package au.com.shiftyjelly.pocketcasts.repositories.fingerprint

import android.accounts.AuthenticatorException
import au.com.shiftyjelly.pocketcasts.repositories.sync.RefreshTokenWrapper
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@Config(manifest = Config.NONE)
@RunWith(RobolectricTestRunner::class)
class CloudFingerprintReferenceFetcherTest {

    /**
     * A fake account session. [access] is the token it holds; null models no signed-in account
     * (fail closed). It records refreshes so a control can tell "renewed the session" from "reused
     * the refused bearer".
     */
    private class FakeSession(var access: String?) : au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAccountTokenProviding {
        var refreshes = 0
        var invalidations = 0

        override suspend fun accessToken(): String? = access

        override fun peekAccessToken(): String? = access

        override fun refreshToken(): String? = "refresh"

        override suspend fun refreshAccessToken(observedAccessToken: String?): String? {
            refreshes++
            invalidations++
            return access
        }
    }

    private fun providerFor(credential: String?, access: String, authServer: MockWebServer?): au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAccountSessionTokenProvider = au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAccountSessionTokenProvider(
        FakeSession(if (credential == null) null else access),
    )

    /** A session that holds a stale token first, then a fresh one — the turn route's 401 posture. */
    private fun refreshingProvider(authServer: MockWebServer): au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAccountSessionTokenProvider = rotatingSession().asTokenProvider()

    private class RotatingSession : au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAccountTokenProviding {
        var refreshes = 0
            private set
        private var rotated = false

        override suspend fun accessToken(): String = if (rotated) "fresh-token" else "stale-token"

        override fun peekAccessToken(): String = if (rotated) "fresh-token" else "stale-token"

        override fun refreshToken(): String? = "session"

        override suspend fun refreshAccessToken(observedAccessToken: String?): String? {
            refreshes++
            rotated = true
            return "fresh-token"
        }

        fun asTokenProvider(): au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAccountSessionTokenProvider = au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAccountSessionTokenProvider(this)
    }

    private fun rotatingSession() = RotatingSession()

    @Suppress("unused")
    private fun legacySessionShape(authServer: MockWebServer): au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAccountSessionTokenProvider {
        val minted = java.util.concurrent.atomic.AtomicInteger(0)
        val session = object : au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAccountTokenProviding {
            override suspend fun accessToken(): String = if (minted.get() == 0) "stale-token" else "fresh-token"

            override fun peekAccessToken(): String = if (minted.get() == 0) "stale-token" else "fresh-token"

            override fun refreshToken(): String? = "session"

            override suspend fun refreshAccessToken(observedAccessToken: String?): String? {
                minted.incrementAndGet()
                return "fresh-token"
            }
        }
        return au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAccountSessionTokenProvider(session)
    }

    /** Convenience: fetch and unwrap Fresh's payload, else null. */
    private fun fetchPayload(
        fetcher: CloudFingerprintReferenceFetcher,
        server: MockWebServer,
        episodeUuid: String = "ep_1",
        cachedEtag: String? = null,
    ): ByteArray? = runBlocking {
        val outcome = fetcher.fetchReference(server.url("/").toString().trimEnd('/'), episodeUuid, "pod_1", cachedEtag)
        (outcome as? CloudFingerprintReferenceFetcher.Fetch.Fresh)?.payload
    }

    private fun mintResponse(access: String): MockResponse = MockResponse().setResponseCode(200)
        .setBody("""{"access_token":"$access","token_type":"Bearer","expires_in":900,"refresh_token":"r-1"}""")

    /** Three one-second checkpoints; the values are placeholders, since these cases pin transport. */
    private fun compactV3Json(format: String = ReferenceFingerprint.AURIS_FORMAT): String {
        val windows = listOf(
            longArrayOf(7L, 9L, 11L),
            longArrayOf(7L, 9L, 11L),
            longArrayOf(7L, 9L, 11L),
        )
        val checkpoints = windows.mapIndexed { index, window -> encodeCheckpoint(window, index) }.joinToString(",")
        return """
            {
              "format": "$format",
              "total_duration": 10.0,
              "checkpoint_interval": 1,
              "checkpoint_duration": 8,
              "timestamp_quantum": 1,
              "checkpoints": [$checkpoints]
            }
        """.trimIndent()
    }

    // Delta 0 for the first window, then 1 per 1s stride (client re-accumulates).
    private fun encodeCheckpoint(hashes: LongArray, index: Int): String {
        val delta = if (index == 0) 0 else 1
        val buffer = ByteBuffer.allocate(hashes.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (hash in hashes) buffer.putInt((hash and 0xFFFFFFFFL).toInt())
        return """[$delta, "${Base64.getEncoder().encodeToString(buffer.array())}"]"""
    }

    @Test
    fun `an undecodable body is not a usable reference`() {
        // The fetch decides usability from the payload alone; building the matcher needs the
        // native library and happens where the reference is used.
        assertNull(ReferenceFingerprint.decode("not json".toByteArray()))
    }

    @Test
    fun `a reference with no checkpoints is not usable`() {
        val json = """
            {
              "format": "fingerprint-compact-v3",
              "total_duration": 10.0,
              "checkpoint_interval": 1,
              "checkpoint_duration": 8,
              "timestamp_quantum": 1,
              "checkpoints": []
            }
        """.trimIndent()
        val decoded = ReferenceFingerprint.decode(json.toByteArray())
        assertNotNull(decoded)
        assertTrue(decoded!!.libraryCheckpoints().isEmpty())
    }

    @Test
    fun `a 200 in another format is not a usable Auris reference`() {
        // Only the Auris endpoint's own format counts here. A body in the transcript host's format
        // parses, but it is not what this endpoint serves, so the fetch treats it as unusable.
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody(compactV3Json(ReferenceFingerprint.TRANSCRIPT_FORMAT)))
        server.start()

        try {
            val auth = MockWebServer()
            auth.start()
            val fetcher = CloudFingerprintReferenceFetcher(providerFor("session", "token", auth))

            assertNull(
                "a payload in another format must not be accepted at the Auris site",
                fetchPayload(fetcher, server),
            )
            auth.shutdown()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `fetchReference sends the Auris access token and the podcast id`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody(compactV3Json()))
        server.start()

        try {
            val auth = MockWebServer()
            auth.start()
            val fetcher = CloudFingerprintReferenceFetcher(providerFor("session", "auris-access-token-1", auth))
            val payload = fetchPayload(fetcher, server)

            assertNotNull(payload)
            assertEquals(3, ReferenceFingerprint.decode(payload!!)!!.libraryCheckpoints().size)

            val request = server.takeRequest()
            assertEquals("/api/v1/episodes/ep_1/fingerprints?podcast_id=pod_1", request.path)
            // The SAME credential the turn route presents -- never the TOFU user_<uuid>.
            assertEquals("Bearer auris-access-token-1", request.getHeader("Authorization"))
            auth.shutdown()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a 401 refreshes the token and retries the request exactly once`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setBody(compactV3Json()))
        server.start()

        try {
            val auth = MockWebServer()
            auth.start()
            val session = rotatingSession()
            val fetcher = CloudFingerprintReferenceFetcher(session.asTokenProvider())
            val payload = fetchPayload(fetcher, server)

            assertNotNull("the retry with the replacement token must succeed", payload)
            assertEquals(2, server.requestCount)
            assertEquals("Bearer stale-token", server.takeRequest().getHeader("Authorization"))
            assertEquals("Bearer fresh-token", server.takeRequest().getHeader("Authorization"))
            assertEquals("exactly one forced session refresh", 1, session.refreshes)
            auth.shutdown()
        } finally {
            server.shutdown()
        }
    }

    /**
     * The first read answers (the request goes out), then the Keystore turns busy: the forced
     * refresh after the 401 cannot read or renew the session.
     */
    private class BusyKeystoreSession : au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAccountTokenProviding {
        private var firstRead = true
        override suspend fun accessToken(): String? {
            if (firstRead) {
                firstRead = false
                return "stale-token"
            }
            // What the account read hands back through the authenticator on a busy Keystore.
            throw AuthenticatorException("The refresh token cannot be read right now")
        }
        override fun peekAccessToken(): String? = "stale-token"
        override fun refreshToken(): String? = "session"
        override suspend fun refreshAccessToken(observedAccessToken: String?): String? = throw RefreshTokenWrapper.TransientFailure()
    }

    @Test
    fun `a busy Keystore on a 401 retry makes the fetch unavailable, not a thrown error`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(401))
        server.start()

        try {
            val fetcher = CloudFingerprintReferenceFetcher(
                au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAccountSessionTokenProvider(BusyKeystoreSession()),
            )
            val outcome = runBlocking {
                fetcher.fetchReference(server.url("/").toString().trimEnd('/'), "ep_1", "pod_1", null)
            }
            assertTrue(
                "the fetch reports unavailable the way it does for no token",
                outcome is CloudFingerprintReferenceFetcher.Fetch.Unavailable,
            )
            assertEquals("the first request went out, the retry does not", 1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a second 401 gives up rather than looping`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(401))
        server.start()

        try {
            val auth = MockWebServer()
            auth.start()
            val session = rotatingSession()
            val fetcher = CloudFingerprintReferenceFetcher(session.asTokenProvider())
            val payload = fetchPayload(fetcher, server)
            assertNull(payload)
            assertEquals("one retry, never a loop", 2, server.requestCount)
            // One refresh for the retry that was made; the second refusal ends the attempt, so a
            // third refresh would mean credentials are being minted on every 401.
            assertEquals("the second 401 does not trigger another refresh", 1, session.refreshes)
            auth.shutdown()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `fetchReference fails closed without a token and never sends the request`() {
        val server = MockWebServer()
        server.start()

        try {
            val fetcher = CloudFingerprintReferenceFetcher(providerFor(null, "unused", null))
            val payload = fetchPayload(fetcher, server)
            assertNull(payload)
            assertEquals("no request may leave without a credential", 0, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `fetchReference returns null on non-success status`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":"catalog_not_found"}"""))
        server.start()

        try {
            val fetcher = CloudFingerprintReferenceFetcher(providerFor(null, "unused", null))
            val outcome = runBlocking { fetcher.fetchReference(server.url("/").toString().trimEnd('/'), "ep_missing", "pod_1") }
            assertTrue("a definitive 404 stays unavailable", outcome is CloudFingerprintReferenceFetcher.Fetch.Unavailable)
        } finally {
            server.shutdown()
        }
    }

// --- ETag revalidation (delta: fingerprint revalidation) ---

    @Test
    fun `a cached etag is sent as If-None-Match and a 304 yields NotModified`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(304).setHeader("ETag", "\"v7\""))
        server.start()

        try {
            val auth = MockWebServer()
            auth.start()
            val fetcher = CloudFingerprintReferenceFetcher(providerFor("session", "tok", auth))
            val outcome = runBlocking {
                fetcher.fetchReference(server.url("/").toString().trimEnd('/'), "ep_1", "pod_1", cachedEtag = "\"v7\"")
            }

            assertTrue(
                "a 304 against the stored etag must be NotModified",
                outcome is CloudFingerprintReferenceFetcher.Fetch.NotModified,
            )
            assertEquals("\"v7\"", (outcome as CloudFingerprintReferenceFetcher.Fetch.NotModified).etag)
            assertEquals("\"v7\"", server.takeRequest().getHeader("If-None-Match"))
            auth.shutdown()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a 200 after revalidation carries the payload and the new etag`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setBody(compactV3Json()).setHeader("ETag", "\"v8\""))
        server.start()

        try {
            val auth = MockWebServer()
            auth.start()
            val fetcher = CloudFingerprintReferenceFetcher(providerFor("session", "tok", auth))
            val fresh = runBlocking {
                fetcher.fetchReference(server.url("/").toString().trimEnd('/'), "ep_1", "pod_1", cachedEtag = "\"v7\"")
            } as CloudFingerprintReferenceFetcher.Fetch.Fresh

            assertEquals("\"v8\"", fresh.etag)
            assertEquals(3, ReferenceFingerprint.decode(fresh.payload)!!.libraryCheckpoints().size)
            assertEquals("the stored etag was still sent", "\"v7\"", server.takeRequest().getHeader("If-None-Match"))
            auth.shutdown()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a 401 refresh keeps the revalidation etag on the retry`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(304).setHeader("ETag", "\"v7\""))
        server.start()

        try {
            val auth = MockWebServer()
            auth.start()
            val session = rotatingSession()
            val fetcher = CloudFingerprintReferenceFetcher(session.asTokenProvider())
            val outcome = runBlocking {
                fetcher.fetchReference(server.url("/").toString().trimEnd('/'), "ep_1", "pod_1", cachedEtag = "\"v7\"")
            }

            assertTrue(outcome is CloudFingerprintReferenceFetcher.Fetch.NotModified)
            server.takeRequest()
            assertEquals("\"v7\"", server.takeRequest().getHeader("If-None-Match"))
            auth.shutdown()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `the fingerprint fetch budget is the spec's 150 seconds`() {
        // cloud-ingestion.md: "Clients give up at 150 s, deliberately shorter than that budget" --
        // the server may spend up to 4 minutes generating a first-play fingerprint, and generation
        // continues after a client leaves. A shorter client budget throws that away: on a first play
        // the reference then never arrives for the whole session. The value is asserted here, not
        // only its plumbing, because the plumbing already carried the wrong number.
        assertEquals(150_000L, FingerprintConstants.CLOUD_REFERENCE_FETCH_TIMEOUT_MS)
    }

    @Test
    fun `the per-call budget fires and reports unavailable`() {
        // The budget is not merely large: it still FIRES. NO_RESPONSE means the server accepts the
        // connection and never answers, so with no read limit the only limit on waiting is the
        // per-call budget itself -- injected here at a few hundred milliseconds. RED AT 10 s: the
        // request would also end Unavailable under the old budget, but with the CONSTANT test
        // pinning 150 s, a budget silently reverted to 10 s fails there and a budget that never
        // fires fails here.
        val server = MockWebServer()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.start()
        val auth = MockWebServer()

        try {
            auth.start()
            val fetcher = CloudFingerprintReferenceFetcher(
                providerFor("session", "auris-access-token-1", auth),
                client = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build(),
                fetchBudgetMs = 300L,
            )
            val outcome = runBlocking {
                fetcher.fetchReference(server.url("/").toString().trimEnd('/'), "ep_1", "pod_1", cachedEtag = null)
            }

            assertTrue(
                "a fetch the budget cancels must report Unavailable, not hang or throw (outcome=$outcome)",
                outcome is CloudFingerprintReferenceFetcher.Fetch.Unavailable,
            )
        } finally {
            server.shutdown()
            auth.shutdown()
        }
    }

    @Test
    fun `the default client has no read limit, so only the budget bounds waiting`() {
        // The fingerprint endpoint sends nothing until the fingerprint is ready (~95 s on a first
        // play). OkHttp's read timeout covers waiting for the response HEADERS, so a default client
        // carrying a 60 s read timeout would cut the request before the 150 s budget. RED AT 10 s:
        // with the old default, the read assertion fails -- connect was already 10 s.
        val fetcher = CloudFingerprintReferenceFetcher(providerFor("session", "auris-access-token-1", null))
        val clientField = CloudFingerprintReferenceFetcher::class.java.getDeclaredField("client").apply { isAccessible = true }
        val client = clientField.get(fetcher) as OkHttpClient
        assertEquals(10_000, client.connectTimeoutMillis)
        assertEquals(0, client.readTimeoutMillis)
    }
}
