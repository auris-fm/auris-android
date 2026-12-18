package au.com.shiftyjelly.pocketcasts.repositories.fingerprint

import android.content.Context
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.repositories.playback.ExoPlayerDataSourceFactory
import au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackManager
import au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState
import au.com.shiftyjelly.pocketcasts.repositories.podcast.ChapterManager
import au.com.shiftyjelly.pocketcasts.utils.fingerprint.FingerprintDecodePolicy
import com.automattic.eventhorizon.EventHorizon
import dagger.Lazy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The revalidation fallback contract (delta: fingerprint revalidation): a failed or unusable
 * revalidation must never drop cloud alignment that a stored reference still supports, and a
 * 304 against an unusable stored payload must retry once without the etag.
 */
@Config(manifest = Config.NONE)
@RunWith(RobolectricTestRunner::class)
class FingerprintTimingManagerCloudReferenceTest {

    private lateinit var manager: FingerprintTimingManager
    private lateinit var store: FileCloudReferenceStore

    @Before
    fun setUp() {
        val playbackManager = mock(PlaybackManager::class.java)
        whenever(playbackManager.playbackStateFlow).thenReturn(MutableStateFlow(PlaybackState()))
        val decodePolicy = mock(FingerprintDecodePolicy::class.java)
        val fetcher = CloudFingerprintReferenceFetcher(noCredentialProvider())
        store = FileCloudReferenceStore(RuntimeEnvironment.getApplication())
        manager = FingerprintTimingManager(
            playbackManager = playbackManager,
            referenceRetriever = mock(FingerprintReferenceRetriever::class.java),
            eventHorizon = mock(EventHorizon::class.java),
            context = mock(Context::class.java),
            chapterManager = Lazy { mock(ChapterManager::class.java) },
            settings = mock(Settings::class.java),
            dataSourceFactory = Lazy { mock(ExoPlayerDataSourceFactory::class.java) },
            pcmTap = FingerprintPcmTap(),
            cloudConfig = mock(SharedPreferencesCloudConfig::class.java),
            cloudFetcher = fetcher,
            cloudReferenceStore = store,
            decodePolicy = decodePolicy,
            generatedChaptersAvailability = org.mockito.kotlin.mock<au.com.shiftyjelly.pocketcasts.repositories.podcast.GeneratedChaptersAvailability> {
                on { isAllowed() } doReturn true
            }
        )
    }

    /** No credential at all: every fetchReference is fail-closed Unavailable, no request leaves. */
    private fun noCredentialProvider() = au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisTokenProvider(
        clientProvider = { null },
        credentialProvider = object : au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAccountCredentialProviding {
            override fun credential(): String? = null
        },
    )

    private fun compactV3Payload(format: String = ReferenceFingerprint.AURIS_FORMAT): ByteArray {
        // Placeholder values: these cases pin the revalidation fallback, not the scores.
        val windows = listOf(
            longArrayOf(7L, 9L, 11L),
            longArrayOf(7L, 9L, 11L),
            longArrayOf(7L, 9L, 11L),
        )
        val checkpoints = windows.mapIndexed { index, window ->
            val buffer = ByteBuffer.allocate(window.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (hash in window) buffer.putInt((hash and 0xFFFFFFFFL).toInt())
            val delta = if (index == 0) 0 else 1
            """[$delta, "${Base64.getEncoder().encodeToString(buffer.array())}"]"""
        }.joinToString(",")
        return """
            {
              "format": "$format",
              "total_duration": 10.0,
              "checkpoint_interval": 1,
              "checkpoint_duration": 8,
              "timestamp_quantum": 1,
              "checkpoints": [$checkpoints]
            }
        """.trimIndent().toByteArray()
    }

    @Test
    fun `a failed revalidation keeps the stored reference instead of dropping alignment`() = runBlocking {
        kotlinx.coroutines.runBlocking {
            store.save("ep_keep", compactV3Payload(), "\"v1\"")

            // No credential -> fetchReference is Unavailable without touching the network.
            val kept = manager.resolveCloudReferencePayload("https://offline.invalid", "ep_keep", "pod_1")

            assertNotNull("a failed revalidation must keep the stored reference", kept)
            assertEquals(3, ReferenceFingerprint.decode(kept!!)!!.libraryCheckpoints().size)
        }
    }

    /** The source decision line the diagnostics read: ONE line per resolve says which source
     *  won -- cloud, or the transcript-sync fallback -- and why, naming the episode. */
    @Test
    fun `a skipped cloud fetch logs one fallback decision naming the episode`() = runBlocking {
        val logs = RecordingLogTree()
        timber.log.Timber.plant(logs)
        try {
            kotlinx.coroutines.runBlocking {
                val kept = manager.resolveCloudReferencePayload("https://offline.invalid", "ep_src_skip", "pod_1")
                assertNull(kept)
            }
            val decisions = logs.lines.filter { it.startsWith("fingerprint ") }
            assertEquals("a resolve logs exactly one decision: $decisions", 1, decisions.size)
            assertEquals(
                "fingerprint source=fallback reason=no-token status=no-reference episode=ep_src_skip",
                decisions.single(),
            )
        } finally {
            timber.log.Timber.uproot(logs)
        }
    }

    @Test
    fun `a kept stored reference logs one cloud decision with the fetch's reason`() = runBlocking {
        val logs = RecordingLogTree()
        timber.log.Timber.plant(logs)
        try {
            store.save("ep_src_keep", compactV3Payload(), "\"v1\"")
            kotlinx.coroutines.runBlocking {
                val kept = manager.resolveCloudReferencePayload("https://offline.invalid", "ep_src_keep", "pod_1")
                assertNotNull(kept)
            }
            val decisions = logs.lines.filter { it.startsWith("fingerprint ") }
            assertEquals("a resolve logs exactly one decision: $decisions", 1, decisions.size)
            assertEquals(
                "fingerprint source=cloud reason=no-token status=kept-stored episode=ep_src_keep",
                decisions.single(),
            )
        } finally {
            timber.log.Timber.uproot(logs)
        }
    }

    /** With a REAL credential the request leaves, and the decision line must still name no
     *  token and no URL -- the assertion has teeth only when a token exists. */
    @Test
    fun `a failed request with a token logs one fallback decision without the token or URL`() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(500))
        server.start()
        val token = "secret-token-value-123"
        val fetcher = CloudFingerprintReferenceFetcher(
            au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisTokenProvider(
                clientProvider = { null },
                credentialProvider = object : au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAccountCredentialProviding {
                    override fun credential(): String = token
                },
            ),
        )
        val logs = RecordingLogTree()
        timber.log.Timber.plant(logs)
        try {
            // A long read budget keeps the stubbed 500 the outcome; the credential provider
            // decides the token, so the request really is built with the bearer.
            kotlinx.coroutines.runBlocking {
                fetcher.fetchReference(server.url("/").toString().trimEnd('/'), "ep_tok", "pod_1", null)
            }
            val decisions = logs.lines.filter { it.startsWith("fingerprint ") }
            assertTrue("a fetch that leaves logs at most one decision: $decisions", decisions.size <= 1)
            assertTrue(
                "no decision line may carry the token or the URL: $logs",
                logs.lines.none { it.contains(token) || it.contains(server.url("/").host) },
            )
        } finally {
            timber.log.Timber.uproot(logs)
            server.shutdown()
        }
    }

    /** The budget that actually fires is the CALL timeout: it must be reported as `timeout`,
     *  not as a generic I/O failure, or the staging question stays unanswered. */
    @Test
    fun `a fetch the budget cancels logs reason timeout`() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE))
        server.start()
        val auth = MockWebServer()
        // A verified token needs the account exchange to answer; the fetch path is what is
        // under test, so the exchange mints a token that never expires.
        auth.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200)
                    .setBody("""{"access_token":"access-1","token_type":"Bearer","expires_in":900,"refresh_token":"r-1"}""")
        }
        auth.start()
        val fetcher = CloudFingerprintReferenceFetcher(
            au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisTokenProvider(
                clientProvider = {
                    au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAuthClient(auth.url("/").toString().trimEnd('/'))
                },
                credentialProvider = object : au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAccountCredentialProviding {
                    override fun credential(): String = "session"
                },
            ),
            client = okhttp3.OkHttpClient.Builder().connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS).build(),
            fetchBudgetMs = 300L,
        )
        val logs = RecordingLogTree()
        timber.log.Timber.plant(logs)
        try {
            val outcome = kotlinx.coroutines.runBlocking {
                fetcher.fetchReference(server.url("/").toString().trimEnd('/'), "ep_timeout", "pod_1", null)
            }
            assertEquals(
                "the budget fires as a call timeout: $outcome",
                "timeout",
                (outcome as CloudFingerprintReferenceFetcher.Fetch.Unavailable).reason,
            )
        } finally {
            timber.log.Timber.uproot(logs)
            server.shutdown()
            auth.shutdown()
        }
    }

    /** Minimal tree that records the formatted message of every logged line. */
    private class RecordingLogTree : timber.log.Timber.Tree() {
        val lines = mutableListOf<String>()
        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            lines.add(message)
        }
    }

    @Test
    fun `a stored reference in another format is not kept by a failed revalidation`() {
        kotlinx.coroutines.runBlocking {
            // The rollout window: a copy cached before the endpoint moved to its current format.
            // Keeping it would align against values this build's Auris path does not accept.
            store.save("ep_stale", compactV3Payload(ReferenceFingerprint.TRANSCRIPT_FORMAT), "\"v1\"")

            val kept = manager.resolveCloudReferencePayload("https://offline.invalid", "ep_stale", "pod_1")

            assertNull("a stored payload in another format is not an Auris reference", kept)
        }
    }

    @Test
    fun `a failure with no stored reference stays unavailable after exactly one fetch`() {
        kotlinx.coroutines.runBlocking {
            val server = MockWebServer()
            server.enqueue(MockResponse().setResponseCode(503))
            server.start()

            try {
                val playbackManager = mock(PlaybackManager::class.java)
                whenever(playbackManager.playbackStateFlow).thenReturn(MutableStateFlow(PlaybackState()))
                val auth = MockWebServer()
                auth.enqueue(
                    MockResponse().setResponseCode(200).setBody(
                        """{"access_token":"tok-1","token_type":"Bearer","expires_in":900,"refresh_token":"r-1"}""",
                    ),
                )
                auth.start()
                val fetcher = CloudFingerprintReferenceFetcher(
                    au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisTokenProvider(
                        clientProvider = {
                            au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAuthClient(auth.url("/").toString().trimEnd('/'))
                        },
                        credentialProvider = object : au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAccountCredentialProviding {
                            override fun credential(): String = "session"
                        },
                    ),
                )
                val managerWithServer = FingerprintTimingManager(
                    playbackManager = playbackManager,
                    referenceRetriever = mock(FingerprintReferenceRetriever::class.java),
                    eventHorizon = mock(EventHorizon::class.java),
                    context = mock(Context::class.java),
                    chapterManager = Lazy { mock(ChapterManager::class.java) },
                    settings = mock(Settings::class.java),
                    dataSourceFactory = Lazy { mock(ExoPlayerDataSourceFactory::class.java) },
                    pcmTap = FingerprintPcmTap(),
                    cloudConfig = mock(SharedPreferencesCloudConfig::class.java),
                    cloudFetcher = fetcher,
                    cloudReferenceStore = store,
                    decodePolicy = mock(FingerprintDecodePolicy::class.java),
                    generatedChaptersAvailability = org.mockito.kotlin.mock<au.com.shiftyjelly.pocketcasts.repositories.podcast.GeneratedChaptersAvailability> {
                on { isAllowed() } doReturn true
            }
                )

                val payload = runBlocking {
                    managerWithServer.resolveCloudReferencePayload(server.url("/").toString().trimEnd('/'), "ep_none", "pod_1")
                }

                assertNull(payload)
                assertEquals("Unavailable must not fire a second attempt", 1, server.requestCount)
                auth.shutdown()
            } finally {
                server.shutdown()
            }
        }
    }

    @Test
    fun `a 304 against an unusable stored payload retries once without the etag`() {
        kotlinx.coroutines.runBlocking {
            val server = MockWebServer()
            server.enqueue(MockResponse().setResponseCode(304).setHeader("ETag", "\"stale\""))
            server.enqueue(MockResponse().setBody(compactV3Payload().toString(Charsets.UTF_8)).setHeader("ETag", "\"fresh\""))
            server.start()

            try {
                val playbackManager = mock(PlaybackManager::class.java)
                whenever(playbackManager.playbackStateFlow).thenReturn(MutableStateFlow(PlaybackState()))
                val auth = MockWebServer()
                // One mint: the provider caches the access token for the whole revalidation chain.
                auth.enqueue(
                    MockResponse().setResponseCode(200).setBody(
                        """{"access_token":"tok-1","token_type":"Bearer","expires_in":900,"refresh_token":"r-1"}""",
                    ),
                )
                auth.start()
                val fetcher = CloudFingerprintReferenceFetcher(
                    au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisTokenProvider(
                        clientProvider = {
                            au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAuthClient(auth.url("/").toString().trimEnd('/'))
                        },
                        credentialProvider = object : au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAccountCredentialProviding {
                            override fun credential(): String = "session"
                        },
                    ),
                )
                val managerWithServer = FingerprintTimingManager(
                    playbackManager = playbackManager,
                    referenceRetriever = mock(FingerprintReferenceRetriever::class.java),
                    eventHorizon = mock(EventHorizon::class.java),
                    context = mock(Context::class.java),
                    chapterManager = Lazy { mock(ChapterManager::class.java) },
                    settings = mock(Settings::class.java),
                    dataSourceFactory = Lazy { mock(ExoPlayerDataSourceFactory::class.java) },
                    pcmTap = FingerprintPcmTap(),
                    cloudConfig = mock(SharedPreferencesCloudConfig::class.java),
                    cloudFetcher = fetcher,
                    cloudReferenceStore = store,
                    decodePolicy = mock(FingerprintDecodePolicy::class.java),
                    generatedChaptersAvailability = org.mockito.kotlin.mock<au.com.shiftyjelly.pocketcasts.repositories.podcast.GeneratedChaptersAvailability> {
                on { isAllowed() } doReturn true
            }
                )
                // Corrupt stored entry: a 304 against it must not trust it.
                store.save("ep_retry", "not json".toByteArray(), "\"stale\"")

                val payload = runBlocking {
                    managerWithServer.resolveCloudReferencePayload(server.url("/").toString().trimEnd('/'), "ep_retry", "pod_1")
                }

                assertNotNull(payload)
                assertEquals(3, ReferenceFingerprint.decode(payload!!)!!.libraryCheckpoints().size)
                assertEquals("\"stale\"", server.takeRequest().getHeader("If-None-Match"))
                assertNull("the retry must be unconditional", server.takeRequest().getHeader("If-None-Match"))
                // The fresh payload replaced the corrupt one for next time.
                val stored = store.load("ep_retry")
                assertEquals("\"fresh\"", stored!!.etag)
                auth.shutdown()
            } finally {
                server.shutdown()
            }
        }
    }
}
