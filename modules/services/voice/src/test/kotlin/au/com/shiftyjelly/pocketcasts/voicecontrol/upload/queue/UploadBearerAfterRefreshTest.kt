package au.com.shiftyjelly.pocketcasts.voicecontrol.upload.queue

import au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAccountSessionTokenProvider
import au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisAccountTokenProviding
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Which bearer an upload presents, when the session rotates under it.
 *
 * The upload asks for a credential before every attempt, not once per queue drain, because a queue
 * can outlive the token it was filled under. Getting this wrong is silent: the server answers 401,
 * the loop retries with the same stale token forever, and nothing is uploaded while the logs show
 * a healthy retry.
 *
 * These controls therefore assert the WIRE, not the provider: what `Authorization` header the
 * server actually received on the first upload and on the one after a refresh.
 */
class UploadBearerAfterRefreshTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var server: MockWebServer

    /** A session that rotates when asked, the way a real renewal does. */
    private class RotatingSession(var access: String) : AurisAccountTokenProviding {
        var refreshes = 0
            private set

        override suspend fun accessToken(): String = access

        override fun peekAccessToken(): String = access

        override fun refreshToken(): String? = "refresh"

        override suspend fun refreshAccessToken(observedAccessToken: String?): String? {
            refreshes++
            access = "access-" + (refreshes + 1)
            return access
        }
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun recording(name: String): FolderQueue.Recording {
        val dir = folder.newFolder(name)
        val metadata = File(dir, "metadata.json").apply { writeText("""{"durationMs":1000}""") }
        val audio = File(dir, "audio.m4a").apply { writeBytes(ByteArray(64)) }
        return FolderQueue.Recording(
            captureId = name,
            folder = dir,
            audio = audio,
            metadata = metadata,
            publishedAtMs = 0,
        )
    }

    private fun uploader(session: RotatingSession): RecordingUploader {
        val uploader = RecordingUploader(
            endpoint = server.url("/api/v1/voice-recordings").toString(),
            client = OkHttpClient.Builder().build(),
            authorization = { AurisAccountSessionTokenProvider(session, NoTermsHold).currentToken() },
            eligible = { true },
            deleteRefused = { _ -> },
        )
        return uploader
    }

    @Test
    fun `an upload after a session refresh carries the new token`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setResponseCode(204))
        val session = RotatingSession("access-1")
        val uploader = uploader(session)

        uploader.send(recording("first"))
        assertEquals("Bearer access-1", server.takeRequest().getHeader("Authorization"))

        // The session renews (a 401 on a cloud call, a renewal timer): the next upload must not
        // present the token that was just replaced.
        session.refreshAccessToken(session.access)
        uploader.send(recording("second"))
        assertEquals(
            "an upload after a refresh must carry the replacement token, not the one it replaced",
            "Bearer access-2",
            server.takeRequest().getHeader("Authorization"),
        )
    }

    @Test
    fun `every attempt asks for the credential rather than reusing one from the start`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setResponseCode(204))
        val asks = AtomicInteger(0)
        val session = RotatingSession("access-1")
        val uploader = RecordingUploader(
            endpoint = server.url("/api/v1/voice-recordings").toString(),
            client = OkHttpClient.Builder().build(),
            authorization = {
                asks.incrementAndGet()
                AurisAccountSessionTokenProvider(session, NoTermsHold).currentToken()
            },
            eligible = { true },
            deleteRefused = { _ -> },
        )

        uploader.send(recording("a"))
        uploader.send(recording("b"))

        assertEquals("two attempts, two credential reads", 2, asks.get())
    }
}

/** The terms rule bypassed: this test owns the bearer path, not the hold. */
private object NoTermsHold : au.com.shiftyjelly.pocketcasts.repositories.sync.TermsOutdatedReading {
    override val outdated = kotlinx.coroutines.flow.MutableStateFlow(false)
}
