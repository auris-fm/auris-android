package au.com.shiftyjelly.pocketcasts.voicecontrol.upload.queue

import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The uploader reads the 403 body and reports whether the refusal was about the terms
 * (docs/specs/accounts.md#accounts): that flag is the one thing that separates a hold (the
 * recording survives, the notice goes up) from an ordinary final refusal (the recording is
 * deleted). Getting it wrong either deletes data the acceptance would have drained, or hoards
 * recordings the server refused for good.
 */
class UploadTermsOutdatedBodyTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var server: MockWebServer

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

    private fun uploader(): RecordingUploader = RecordingUploader(
        endpoint = server.url("/api/v1/voice-recordings").toString(),
        client = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build(),
        authorization = { "bearer" },
    )

    @Test
    fun `a 403 whose body names terms_outdated is answered as a hold`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(403)
                .setBody("""{"error":"terms_outdated","message":"accept the current terms"}"""),
        )
        val answer = uploader().send(recording("held"))
        assertEquals(403, answer?.statusCode)
        assertTrue(answer?.termsOutdated == true)
    }

    @Test
    fun `a 403 about something else is NOT a hold`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(403)
                .setBody("""{"error":"not_shared","message":"sharing is off"}"""),
        )
        val answer = uploader().send(recording("refused"))
        assertEquals(403, answer?.statusCode)
        assertFalse(answer?.termsOutdated == true)
    }
}
