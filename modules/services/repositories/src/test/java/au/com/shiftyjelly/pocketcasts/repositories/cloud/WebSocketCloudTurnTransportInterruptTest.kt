package au.com.shiftyjelly.pocketcasts.repositories.cloud

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * The client-side half of the interruption contract (cloud-assistant.md > Interruption): genuine speech onset during a playing answer stops the output, and the caller
 * reports the interruption to the server. Two paths:
 *
 * 1. The turn socket is still OPEN — an `interrupt` frame goes out on it immediately.
 * 2. The socket is already closed (the server sent `done` while buffered audio still played) —
 *    the transport reports no live socket, and the caller keeps a pending `interrupts` report for
 *    the next turn's authentication frame in the same conversation.
 *
 * These tests pin the transport's own share: which path is live, the exact wire shape of both
 * frames, and the omission rules (a null playback position is absent, an absent report leaves
 * the auth frame byte-identical to the frame that existed before the field).
 */
class WebSocketCloudTurnTransportInterruptTest {

    /** A real WebSocket fake: captures every text send, answers true. */
    private class RecordingSocket : WebSocket {
        val sentTexts = CopyOnWriteArrayList<String>()
        var closed = false
        var cancelled = false
        override fun send(text: String): Boolean {
            sentTexts.add(text)
            return true
        }
        override fun send(bytes: okio.ByteString) = false
        override fun close(code: Int, reason: String?) = true.also { closed = true }
        override fun cancel() {
            cancelled = true
            closed = true
        }
        override fun request(): Request = mock()
        override fun queueSize(): Long = 0L
    }

    /** An ADOPTED connection fake: captures sends and close, the way a held early socket answers. */
    private class FakeConnection : au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnConnection {
        val sentTexts = CopyOnWriteArrayList<String>()

        @Volatile var closed = false
        override val ownerTag = "utt-1"
        override val openedAtMs = 0L
        override val isSpent = false
        override fun adopt() = true
        override val isClosed: Boolean get() = closed
        override fun close() {
            closed = true
        }
        override fun send(text: String): Boolean {
            sentTexts.add(text)
            return true
        }
    }

    private class CapturingOkHttpClient : OkHttpClient() {
        var listener: WebSocketListener? = null
        val socket = RecordingSocket()
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            this.listener = listener
            return socket
        }
    }

    private fun frame() = CloudTurnFrame.Authenticate(
        conversationId = "11111111-1111-4111-8111-111111111111",
        conversationMode = CloudConversationMode.Create,
        accessToken = "token",
        requestId = "req-1",
        request = "play something",
        context = CloudRouteContext(),
        capabilities = emptyList(),
        codecs = listOf("opus@48k"),
        routeHint = null,
    )

    private val connectedJson =
        """{"type":"connected","codec":"opus@48k","reservation_id":"r-1"}"""

    private fun interruptJsons(socket: RecordingSocket) = socket.sentTexts.filter {
        it.contains("\"interrupt\"")
    }

    /** PATH 1: the socket is open — the interrupt frame goes out on it, in the spec's shape. */
    @Test
    fun `an interrupt on an open socket sends the interrupt frame`() = runBlocking {
        val client = CapturingOkHttpClient()
        val transport = WebSocketCloudTurnTransport("https://example.invalid", client)
        val job = launch { transport.exchange(frame()).collect {} }
        withTimeout(5_000) { while (client.listener == null) delay(10) }
        val l = client.listener!!
        val s = client.socket
        val upgrading = mock<Response>().also { whenever(it.code).thenReturn(101) }
        l.onOpen(s, upgrading)
        l.onMessage(s, connectedJson)
        delay(100)

        val sent = transport.sendInterrupt("req-1", 1200L)

        assertTrue("an open live socket must carry the interrupt", sent)
        val frames = interruptJsons(client.socket)
        assertEquals(
            "exactly one interrupt frame on the wire",
            listOf("""{"type":"interrupt","request_id":"req-1","playback_position_ms":1200}"""),
            frames,
        )
        job.cancel()
    }

    /** A null playback position is a real omission, not a zero. */
    @Test
    fun `an interrupt without a playback position omits the field`() = runBlocking {
        val client = CapturingOkHttpClient()
        val transport = WebSocketCloudTurnTransport("https://example.invalid", client)
        val job = launch { transport.exchange(frame()).collect {} }
        withTimeout(5_000) { while (client.listener == null) delay(10) }
        val l = client.listener!!
        val s = client.socket
        val upgrading = mock<Response>().also { whenever(it.code).thenReturn(101) }
        l.onOpen(s, upgrading)
        l.onMessage(s, connectedJson)
        delay(100)

        val sent = transport.sendInterrupt("req-1", null)

        assertTrue(sent)
        assertEquals(
            listOf("""{"type":"interrupt","request_id":"req-1"}"""),
            interruptJsons(client.socket),
        )
        job.cancel()
    }

    /** No exchange, no socket: the caller learns the socket is not live and keeps the report. */
    @Test
    fun `an interrupt before the socket opens reports no live socket`() {
        val client = CapturingOkHttpClient()
        val transport = WebSocketCloudTurnTransport("https://example.invalid", client)
        assertFalse(transport.sendInterrupt("req-1", 100L))
        assertTrue("no frame may leave without a socket", client.socket.sentTexts.isEmpty())
    }

    /** After the server's terminal the exchange tears the socket down: path 2, not path 1. */
    @Test
    fun `an interrupt after the server terminal reports no live socket`() = runBlocking {
        val client = CapturingOkHttpClient()
        val transport = WebSocketCloudTurnTransport("https://example.invalid", client)
        val job = launch { transport.exchange(frame()).collect {} }
        withTimeout(5_000) { while (client.listener == null) delay(10) }
        val l = client.listener!!
        val s = client.socket
        val upgrading = mock<Response>().also { whenever(it.code).thenReturn(101) }
        l.onOpen(s, upgrading)
        l.onMessage(s, connectedJson)
        l.onMessage(
            s,
            """{"type":"done","outcome":"completed","reservation_id":"r-1"}""",
        )
        withTimeout(5_000) { job.join() }

        assertFalse("a torn-down socket is not a live interrupt path", transport.sendInterrupt("req-1", 100L))
        assertTrue("no interrupt frame may leave after the socket is gone", interruptJsons(client.socket).isEmpty())
    }

    /** The auth frame carries the pending report as ONE OBJECT — the server rejects an array. */
    @Test
    fun `the auth frame serialises the pending interrupt as an object and omits the field when absent`() {
        val adapter = CloudRouteJson.authenticateAdapter
        val writer = okio.Buffer()
        val jsonWriter = com.squareup.moshi.JsonWriter.of(writer)

        adapter.toJson(jsonWriter, frame())
        jsonWriter.flush()
        val without = writer.readUtf8()
        assertFalse("an absent report must be omitted: $without", without.contains("interrupts"))

        val writer2 = okio.Buffer()
        val jsonWriter2 = com.squareup.moshi.JsonWriter.of(writer2)
        adapter.toJson(
            jsonWriter2,
            frame().copy(
                interrupts = CloudTurnFrame.InterruptReport(requestId = "req-0", playbackPositionMs = 750L),
            ),
        )
        jsonWriter2.flush()
        val with = writer2.readUtf8()
        assertTrue("the report must ride the auth frame: $with", with.contains("\"interrupts\""))
        assertTrue("ONE OBJECT, not an array (the server's parser rejects arrays): $with", with.contains("\"interrupts\":{\"request_id\":\"req-0\",\"playback_position_ms\":750}"))
        assertFalse("no array form may appear: $with", with.contains("\"interrupts\":["))
    }

    /** A report without a position serialises without the field, not with a zero. */
    @Test
    fun `a pending interrupt without a position omits playback_position_ms`() {
        val adapter = CloudRouteJson.authenticateAdapter
        val writer = okio.Buffer()
        val jsonWriter = com.squareup.moshi.JsonWriter.of(writer)
        adapter.toJson(
            jsonWriter,
            frame().copy(
                interrupts = CloudTurnFrame.InterruptReport(requestId = "req-0", playbackPositionMs = null),
            ),
        )
        jsonWriter.flush()
        val json = writer.readUtf8()
        assertTrue(json.contains("\"interrupts\""))
        assertTrue(json.contains("\"request_id\":\"req-0\""))
        assertNull("\"playback_position_ms\" must be absent", Regex("\"playback_position_ms\"").find(json))
    }

    /** Termination must close the socket the interrupt would have used — the DIALLED one. */
    @Test
    fun `terminate closes the dialled socket and the interrupt then finds no live connection`() = runBlocking {
        val client = CapturingOkHttpClient()
        val transport = WebSocketCloudTurnTransport("https://example.invalid", client)
        val job = launch { transport.exchange(frame()).collect {} }
        withTimeout(5_000) { while (client.listener == null) delay(10) }
        val l = client.listener!!
        val upgrading = mock<Response>().also { whenever(it.code).thenReturn(101) }
        l.onOpen(client.socket, upgrading)
        l.onMessage(client.socket, connectedJson)
        delay(100)

        transport.terminate()

        assertTrue("the dialled socket is cancelled, not left open", client.socket.cancelled)
        assertEquals(
            "after termination the interrupt finds no live connection",
            false,
            transport.sendInterrupt("req-1", null),
        )
        job.cancel()
    }

    /** Termination must reach an ADOPTED connection too — never only the dialled socket. */
    @Test
    fun `terminate closes an adopted connection`() = runBlocking {
        val client = CapturingOkHttpClient()
        val transport = WebSocketCloudTurnTransport("https://example.invalid", client)
        val connection = FakeConnection()
        transport.adopt(connection)
        val job = launch { transport.exchange(frame()).collect {} }
        withTimeout(5_000) { while (connection.sentTexts.isEmpty()) delay(10) }

        transport.terminate()

        assertTrue("the adopted connection is closed, not left open", connection.closed)
        assertEquals(
            "after termination the interrupt finds no live connection on the adopted socket either",
            false,
            transport.sendInterrupt("req-1", null),
        )
        job.cancel()
    }
}
