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
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock

/**
 * Drives the REAL [WebSocketCloudTurnTransport] — the transport's own listener, its own send
 * path, its own decode point — against a recording observer, for the pre-Connected refusal
 * cases the silent-refusal diagnosis turns on.
 *
 * Unlike hand-driven sink tests, no observer callback here is invoked by the test: every
 * recorded event is emitted by the transport's own onOpen/onMessage/onFailure/send wiring.
 * Removing a real callback wiring therefore fails these tests.
 */
class WebSocketCloudTurnTransportRefusalTest {

    /** Records what the transport ACTUALLY reports, in order. */
    private class RecordingObserver : CloudTurnTransportObserver {
        val events = CopyOnWriteArrayList<String>()
        override fun onAuthResolved(requestId: String, outcome: CloudTurnTransportObserver.AuthOutcome) {
            events += "auth:${outcome.name}"
        }
        override fun onSocketOpened(requestId: String) {
            events += "socket_opened"
        }
        override fun onSendAttempted(requestId: String) {
            events += "send_attempted"
        }
        override fun onSendResult(requestId: String, outcome: CloudTurnTransportObserver.SendOutcome) {
            events += "send:${outcome.name}"
        }
        override fun onTerminalReceived(requestId: String, origin: CloudTurnTransportObserver.TerminalOrigin, errorCode: String?) {
            events += "terminal:${origin.name}:$errorCode"
        }
        override fun onConnectionFailed(requestId: String, stillNeeded: Boolean) {
            events += if (stillNeeded) "connection_failed" else "connection_failed_after_end"
        }
    }

    /** Captures the listener the real transport installs, and records real send calls. */
    private class CapturingOkHttpClient : OkHttpClient() {
        var listener: WebSocketListener? = null
            private set
        var socket: WebSocket? = null
            private set
        var sendReturn = true
        val sendCalls = CopyOnWriteArrayList<String>()

        /** Lets a test substitute its own throwing socket before the transport installs its own. */
        fun overrideSocket(socket: WebSocket) {
            this.socket = socket
        }

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            this.listener = listener
            return mock<WebSocket>().also { s ->
                this.socket = s
                org.mockito.kotlin.whenever(s.send(org.mockito.kotlin.any<String>())).thenAnswer { inv ->
                    sendCalls += inv.getArgument<String>(0)
                    sendReturn
                }
            }
        }
    }

    private fun frame(requestId: String = "req-refusal") = CloudTurnFrame.Authenticate(
        conversationId = "11111111-1111-4111-8111-111111111111",
        conversationMode = CloudConversationMode.Create,
        accessToken = "token",
        requestId = requestId,
        request = "play something",
        context = au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteContext(),
        capabilities = emptyList(),
        codecs = listOf("opus@48k"),
        routeHint = null,
    )

    /** The REAL limit refusal: 101 handshake, real send, then an error frame BEFORE protocol Connected. */
    @Test
    fun `server limit_exceeded after real open-send records terminal at decode before protocol Connected`() = runBlocking {
        val client = CapturingOkHttpClient()
        val observer = RecordingObserver()
        val transport = WebSocketCloudTurnTransport("https://example.invalid", client, observer)

        val events = CopyOnWriteArrayList<CloudRouteEvent>()
        val job = launch { transport.exchange(frame()).collect { events.add(it) } }

        withTimeout(5_000) { while (client.listener == null) delay(10) }
        // The real transport requires the 101 handshake; onOpen drives the actual auth send.
        val upgrading = mock<Response>().also { org.mockito.kotlin.whenever(it.code).thenReturn(101) }
        client.listener!!.onOpen(client.socket!!, upgrading)
        withTimeout(5_000) { while (client.sendCalls.isEmpty()) delay(10) }
        val l = client.listener!!
        val s = client.socket!!

        // The refusal: the server answers the auth frame with limit_exceeded BEFORE any
        // protocol Connected handshake — the owner's observed staging behavior.
        l.onMessage(s, """{"type":"error","code":"limit_exceeded","message":""}""")
        delay(200)
        job.cancel()

        assertTrue(
            "socket_opened must be recorded — the TCP open truthfully preceded the refusal: ${observer.events}",
            observer.events.contains("socket_opened"),
        )
        assertTrue(
            "send attempt must precede the refusal: ${observer.events}",
            observer.events.contains("send_attempted") && observer.events.contains("send:ACCEPTED"),
        )
        assertTrue(
            "terminal must be recorded at the transport's decode point: ${observer.events}",
            observer.events.contains("terminal:SERVER_ERROR:limit_exceeded"),
        )
        assertTrue(
            "the flow must surface the server error event: $events",
            events.any { it is CloudRouteEvent.Error && it.code == "limit_exceeded" },
        )
        assertEquals(
            "no protocol Connected may have been delivered: $events",
            false,
            events.any { it is CloudRouteEvent.Connected },
        )
    }

    /** An unencodable auth frame is ENCODE_FAILED — send was never attempted. */
    @Test
    fun `unencodable frame records ENCODE_FAILED without a send attempt`() = runBlocking {
        val client = CapturingOkHttpClient()
        val observer = RecordingObserver()
        val transport = WebSocketCloudTurnTransport("https://example.invalid", client, observer)

        val badFrame = frame().copy(conversationId = "not-a-uuid")
        val events = CopyOnWriteArrayList<CloudRouteEvent>()
        val job = launch { transport.exchange(badFrame).collect { events.add(it) } }

        withTimeout(5_000) { while (client.listener == null) delay(10) }
        val upgrading = mock<Response>().also { org.mockito.kotlin.whenever(it.code).thenReturn(101) }
        client.listener!!.onOpen(client.socket!!, upgrading)
        delay(300)
        job.cancel()

        assertEquals(
            "encode failure is its own bounded outcome: ${observer.events}",
            true,
            observer.events.contains("send:ENCODE_FAILED"),
        )
        assertEquals(
            "no send attempt may be claimed when encode failed: ${observer.events}",
            false,
            observer.events.contains("send_attempted"),
        )
        assertTrue("nothing reached the socket", client.sendCalls.isEmpty())
        assertTrue(
            "the turn must end with the local terminal: $events",
            events.any { it is CloudRouteEvent.Error && it.code == CloudRouteErrorCodes.CONNECTION_LOST },
        )
    }

    /** A throwing send is SEND_THREW — acceptance unknown, not a clean rejection. */
    @Test
    fun `throwing send records SEND_THREW and ends the turn locally`() = runBlocking {
        val client = CapturingOkHttpClient()
        val observer = RecordingObserver()
        val transport = WebSocketCloudTurnTransport("https://example.invalid", client, observer)
        // Simulate a socket whose send throws (channel closing underneath us).
        val throwingSocket = mock<WebSocket>().also { s ->
            org.mockito.kotlin.whenever(s.send(org.mockito.kotlin.any<String>())).thenThrow(RuntimeException("socket closed"))
        }
        client.overrideSocket(throwingSocket)

        val events = CopyOnWriteArrayList<CloudRouteEvent>()
        val job = launch { transport.exchange(frame()).collect { events.add(it) } }

        withTimeout(5_000) { while (client.listener == null) delay(10) }
        val upgrading = mock<Response>().also { org.mockito.kotlin.whenever(it.code).thenReturn(101) }
        client.listener!!.onOpen(throwingSocket, upgrading)
        delay(300)
        job.cancel()

        assertTrue(
            "send attempt must be recorded before the throw: ${observer.events}",
            observer.events.contains("send_attempted"),
        )
        assertTrue(
            "a throwing send must be SEND_THREW: ${observer.events}",
            observer.events.contains("send:SEND_THREW"),
        )
        assertEquals(
            "acceptance is unknown — never claim ACCEPTED or REJECTED: ${observer.events}",
            false,
            observer.events.contains("send:ACCEPTED") || observer.events.contains("send:REJECTED"),
        )
        assertTrue(
            "the turn must end with the local terminal: $events",
            events.any { it is CloudRouteEvent.Error && it.code == CloudRouteErrorCodes.CONNECTION_LOST },
        )
    }

    /** Auth-then-send boundary: the real send path records attempt then result. */
    @Test
    fun `real send path records attempt before accepted result`() = runBlocking {
        val client = CapturingOkHttpClient()
        val observer = RecordingObserver()
        val transport = WebSocketCloudTurnTransport("https://example.invalid", client, observer)

        val job = launch { transport.exchange(frame()).collect { } }

        withTimeout(5_000) { while (client.listener == null) delay(10) }
        // The real transport sends the auth frame from its own onOpen handler.
        // The real transport requires a 101 handshake before it will send.
        val upgrading = mock<Response>().also { org.mockito.kotlin.whenever(it.code).thenReturn(101) }
        client.listener!!.onOpen(client.socket!!, upgrading)
        withTimeout(5_000) { while (client.sendCalls.isEmpty()) delay(10) }
        delay(100)
        job.cancel()

        val attemptIdx = observer.events.indexOf("send_attempted")
        val acceptedIdx = observer.events.indexOf("send:ACCEPTED")
        assertTrue("send attempt must be recorded: ${observer.events}", attemptIdx >= 0)
        assertTrue("send result must be recorded: ${observer.events}", acceptedIdx >= 0)
        assertTrue(
            "attempt must precede result: ${observer.events}",
            attemptIdx < acceptedIdx,
        )
        assertTrue("the auth frame was really handed to the socket", client.sendCalls.isNotEmpty())
    }

    /** A rejected send (webSocket.send returns false) must be a distinct bounded outcome. */
    @Test
    fun `send returning false records REJECTED, not ACCEPTED`() = runBlocking {
        val client = CapturingOkHttpClient().apply { sendReturn = false }
        val observer = RecordingObserver()
        val transport = WebSocketCloudTurnTransport("https://example.invalid", client, observer)

        val job = launch { transport.exchange(frame()).collect { } }

        withTimeout(5_000) { while (client.listener == null) delay(10) }
        val upgrading = mock<Response>().also { org.mockito.kotlin.whenever(it.code).thenReturn(101) }
        client.listener!!.onOpen(client.socket!!, upgrading)
        withTimeout(5_000) { while (client.sendCalls.isEmpty()) delay(10) }
        delay(100)
        job.cancel()

        assertTrue(
            "false return must be REJECTED: ${observer.events}",
            observer.events.contains("send:REJECTED"),
        )
        assertEquals("must not claim ACCEPTED: ${observer.events}", false, observer.events.contains("send:ACCEPTED"))
    }

    /** Socket failure before any server message: connection failure, no server terminal. */
    @Test
    fun `onFailure before Connected records connection failure without a server terminal`() = runBlocking {
        val client = CapturingOkHttpClient()
        val observer = RecordingObserver()
        val transport = WebSocketCloudTurnTransport("https://example.invalid", client, observer)

        val events = CopyOnWriteArrayList<CloudRouteEvent>()
        val job = launch { transport.exchange(frame()).collect { events.add(it) } }

        withTimeout(5_000) { while (client.listener == null) delay(10) }
        delay(100)
        client.listener!!.onFailure(client.socket!!, RuntimeException("handshake refused"), null)
        delay(200)
        job.cancel()

        assertTrue(
            "connection failure must be recorded by the real onFailure wiring: ${observer.events}",
            observer.events.contains("connection_failed"),
        )
        assertEquals(
            "no server terminal may be claimed for a local failure: ${observer.events}",
            false,
            observer.events.any { it.startsWith("terminal:") },
        )
        assertTrue(
            "the flow must end with the local connection_lost terminal: $events",
            events.any { it is CloudRouteEvent.Error && it.code == CloudRouteErrorCodes.CONNECTION_LOST },
        )
    }

    @Test
    fun `flow completes after terminal event`() = runBlocking {
        val client = CapturingOkHttpClient()
        val transport = WebSocketCloudTurnTransport("https://example.invalid", client, RecordingObserver())
        var completed = false
        val job = launch {
            transport.exchange(frame()).collect { }
            completed = true
        }
        withTimeout(5_000) { while (client.listener == null) delay(10) }
        val upgrading = mock<Response>().also { org.mockito.kotlin.whenever(it.code).thenReturn(101) }
        client.listener!!.onOpen(client.socket!!, upgrading)
        withTimeout(5_000) { while (client.sendCalls.isEmpty()) delay(10) }
        client.listener!!.onMessage(client.socket!!, """{"type":"error","code":"limit_exceeded","message":""}""")
        withTimeout(5_000) {
            while (!completed) delay(10)
        }
        job.cancel()
    }

    @Test
    fun `connected then multiple nonterminal frames then done streams without truncation and completes`() = runBlocking {
        val client = CapturingOkHttpClient()
        val transport = WebSocketCloudTurnTransport("https://example.invalid", client, RecordingObserver())
        val events = CopyOnWriteArrayList<CloudRouteEvent>()
        var completed = false
        val job = launch {
            transport.exchange(frame()).collect { events.add(it) }
            completed = true
        }
        withTimeout(5_000) { while (client.listener == null) delay(10) }
        val upgrading = mock<Response>().also { org.mockito.kotlin.whenever(it.code).thenReturn(101) }
        client.listener!!.onOpen(client.socket!!, upgrading)
        withTimeout(5_000) { while (client.sendCalls.isEmpty()) delay(10) }
        val l = client.listener!!
        val s = client.socket!!
        // Handshake, then a HEALTHY stream: nonterminal frames must not close the flow.
        l.onMessage(s, """{"type":"connected","codec":"opus@48k","request_id":"rid","reservation_id":"res"}""")
        l.onMessage(s, """{"type":"action","tool":"playback","action":"pause","params":{},"turn_id":"rid"}""")
        l.onMessage(s, """{"type":"action","tool":"playback","action":"pause","params":{},"turn_id":"rid"}""")
        try {
            withTimeout(2_000) { while (events.size < 3) delay(10) }
        } catch (t: Throwable) {
            throw AssertionError("nonterminal frames did not arrive: " + events.map { it::class.simpleName }, t)
        }
        l.onMessage(
            s,
            """{"type":"done","outcome":"completed","usage":{"input_tokens":1,"output_tokens":2,"speech":{"amount":1.5,"unit":"seconds"}}}""",
        )
        try {
            withTimeout(5_000) { while (!completed) delay(10) }
        } catch (t: Throwable) {
            throw AssertionError("flow did not complete after done: " + events.map { it::class.simpleName }, t)
        }
        assertEquals(4, events.size)
        assertTrue(events[3] is CloudRouteEvent.Done)
        job.cancel()
    }

    @Test
    fun `server error after nonterminal frames completes the flow with the error`() = runBlocking {
        val client = CapturingOkHttpClient()
        val transport = WebSocketCloudTurnTransport("https://example.invalid", client, RecordingObserver())
        val events = CopyOnWriteArrayList<CloudRouteEvent>()
        var completed = false
        val job = launch {
            transport.exchange(frame()).collect { events.add(it) }
            completed = true
        }
        withTimeout(5_000) { while (client.listener == null) delay(10) }
        val upgrading = mock<Response>().also { org.mockito.kotlin.whenever(it.code).thenReturn(101) }
        client.listener!!.onOpen(client.socket!!, upgrading)
        withTimeout(5_000) { while (client.sendCalls.isEmpty()) delay(10) }
        val l = client.listener!!
        val s = client.socket!!
        l.onMessage(s, """{"type":"connected","codec":"opus@48k","request_id":"rid","reservation_id":"res"}""")
        l.onMessage(s, """{"type":"action","tool":"playback","action":"pause","params":{},"turn_id":"rid"}""")
        try {
            withTimeout(2_000) { while (events.size < 2) delay(10) }
        } catch (t: Throwable) {
            throw AssertionError("nonterminal frames did not arrive: " + events.map { it::class.simpleName }, t)
        }
        l.onMessage(s, """{"type":"error","code":"limit_exceeded","message":""}""")
        try {
            withTimeout(5_000) { while (!completed) delay(10) }
        } catch (t: Throwable) {
            throw AssertionError("flow did not complete after error: " + events.map { it::class.simpleName }, t)
        }
        assertTrue(events.last() is CloudRouteEvent.Error)
        job.cancel()
    }

    /**
     * A socket that dies while the turn is still waiting for its answer is a CONNECTION FAILURE.
     * Nothing has ended the turn and nothing has cancelled it, so the failure is news.
     */
    @Test
    fun `socket failure before any terminal is reported as a connection failure`() = runBlocking {
        val client = CapturingOkHttpClient()
        val observer = RecordingObserver()
        val transport = WebSocketCloudTurnTransport("https://example.invalid", client, observer)

        val job = launch { transport.exchange(frame()).collect { } }

        withTimeout(5_000) { while (client.listener == null) delay(10) }
        val upgrading = mock<Response>().also { org.mockito.kotlin.whenever(it.code).thenReturn(101) }
        client.listener!!.onOpen(client.socket!!, upgrading)
        withTimeout(5_000) { while (client.sendCalls.isEmpty()) delay(10) }
        client.listener!!.onMessage(
            client.socket!!,
            """{"type":"connected","codec":"opus@48k","request_id":"rid","reservation_id":"res"}""",
        )
        // Mid-answer death: Connected arrived, no terminal ever did.
        client.listener!!.onFailure(client.socket!!, java.io.IOException("socket closed"), null)
        delay(200)
        job.cancel()

        assertTrue(
            "a failure while the turn still needed the socket must be reported as one: ${observer.events}",
            observer.events.contains("connection_failed"),
        )
        assertEquals(
            "it must not be reported as a post-end teardown: ${observer.events}",
            false,
            observer.events.contains("connection_failed_after_end"),
        )
    }

    /**
     * A socket that dies AFTER the server's terminal is teardown, not a connection failure: the
     * turn already has its answer and does not need the socket any more.
     */
    @Test
    fun `socket failure after the server terminal is a teardown, not a connection failure`() = runBlocking {
        val client = CapturingOkHttpClient()
        val observer = RecordingObserver()
        val transport = WebSocketCloudTurnTransport("https://example.invalid", client, observer)

        val job = launch { transport.exchange(frame()).collect { } }

        withTimeout(5_000) { while (client.listener == null) delay(10) }
        val upgrading = mock<Response>().also { org.mockito.kotlin.whenever(it.code).thenReturn(101) }
        client.listener!!.onOpen(client.socket!!, upgrading)
        withTimeout(5_000) { while (client.sendCalls.isEmpty()) delay(10) }
        client.listener!!.onMessage(
            client.socket!!,
            """{"type":"connected","codec":"opus@48k","request_id":"rid","reservation_id":"res"}""",
        )
        client.listener!!.onMessage(
            client.socket!!,
            """{"type":"done","outcome":"completed","usage":{"input_tokens":42,"output_tokens":150,"speech":{"amount":null,"unit":"unavailable"}}}""",
        )
        delay(100)
        // The close that follows a finished turn.
        client.listener!!.onFailure(client.socket!!, java.io.IOException("socket closed"), null)
        delay(200)
        job.cancel()

        assertTrue(
            "the terminal must have been recorded first: ${observer.events}",
            observer.events.contains("terminal:SERVER_DONE:done"),
        )
        assertTrue(
            "a close after the terminal must be reported as teardown: ${observer.events}",
            observer.events.contains("connection_failed_after_end"),
        )
        assertEquals(
            "a finished turn must not be reported as having lost its connection: ${observer.events}",
            false,
            observer.events.contains("connection_failed"),
        )
    }

    /**
     * A socket that dies after the exchange was CANCELLED is teardown too: cancelling closes the
     * socket, and that close coming back through the listener is the consequence of the
     * cancellation, not a connection the turn lost.
     */
    @Test
    fun `socket failure after the exchange was cancelled is a teardown`() = runBlocking {
        val client = CapturingOkHttpClient()
        val observer = RecordingObserver()
        val transport = WebSocketCloudTurnTransport("https://example.invalid", client, observer)

        val job = launch { transport.exchange(frame()).collect { } }

        withTimeout(5_000) { while (client.listener == null) delay(10) }
        val upgrading = mock<Response>().also { org.mockito.kotlin.whenever(it.code).thenReturn(101) }
        client.listener!!.onOpen(client.socket!!, upgrading)
        withTimeout(5_000) { while (client.sendCalls.isEmpty()) delay(10) }
        client.listener!!.onMessage(
            client.socket!!,
            """{"type":"connected","codec":"opus@48k","request_id":"rid","reservation_id":"res"}""",
        )
        // The collector goes away — the exchange is cancelled and closes its socket.
        job.cancel()
        delay(200)
        // The close surfaces through the same listener.
        client.listener!!.onFailure(client.socket!!, java.io.IOException("socket closed"), null)
        delay(200)

        assertTrue(
            "a close after cancellation must be reported as teardown: ${observer.events}",
            observer.events.contains("connection_failed_after_end"),
        )
        assertEquals(
            "a cancelled turn must not be reported as having lost its connection: ${observer.events}",
            false,
            observer.events.contains("connection_failed"),
        )
    }
}
