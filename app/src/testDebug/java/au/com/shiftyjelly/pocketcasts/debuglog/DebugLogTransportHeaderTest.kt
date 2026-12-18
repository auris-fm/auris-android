package au.com.shiftyjelly.pocketcasts.debuglog

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * The staging route is unauthenticated (docs/specs/debug-log-upload.md): the request the
 * transport actually puts on the wire carries no `Authorization` header, whatever the
 * sign-in state of the device.
 */
class DebugLogTransportHeaderTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(204))
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `the posted request carries no Authorization header`() {
        val transport = HttpDebugLogTransport(server.url("/").toString().trimEnd('/'))
        assertEquals(204, transport.post("""{"lines":[]}"""))
        val request = server.takeRequest()
        assertEquals("/api/v1/debug/logs", request.path)
        assertNull(request.getHeader("Authorization"))
        assertNull(request.getHeader("authorization"))
    }
}
