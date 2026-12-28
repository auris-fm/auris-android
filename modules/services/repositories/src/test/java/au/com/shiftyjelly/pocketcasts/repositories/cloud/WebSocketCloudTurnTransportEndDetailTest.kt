package au.com.shiftyjelly.pocketcasts.repositories.cloud

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.channels.Channel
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock

/**
 * EVERY route socket that ends without giving the turn its terminal must tell the observer WHY it
 * ended, in bounded, persistable detail: the phase it died in (upgrade, before the first frame, or
 * mid-stream), the close or response code, the exception class and message, and the time from open
 * to the last frame.
 *
 * Production use: the owner's phone talks to staging through a proxy tunnel whose drops are
 * indistinguishable from a server failure in the current trace — the sink persisted only "this
 * connection failed". One repro with the detail below pins the cause without logcat: an upgrade
 * timeout names the tunnel's connect path, a mid-frame reset names the tunnel's data path, and an
 * app-initiated close names our own teardown.
 *
 * Diagnostics only: the transport's turn outcomes, retry behavior and channel contents are
 * unchanged. The detail rides the SAME observer call the sink already persists
 * ([CloudTurnTransportObserver.onConnectionEnded], whose default delegates to the legacy
 * [CloudTurnTransportObserver.onConnectionFailed]).
 */
class WebSocketCloudTurnTransportEndDetailTest {

    private class CapturingOkHttpClient : OkHttpClient() {
        var listener: WebSocketListener? = null
            private set
        var socket: WebSocket? = null
            private set

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            this.listener = listener
            return mock<WebSocket>().also { this.socket = it }
        }
    }

    private open class NoopObserver : CloudTurnTransportObserver {
        override fun onAuthResolved(requestId: String, outcome: CloudTurnTransportObserver.AuthOutcome) {}
        override fun onSocketOpened(requestId: String) {}
        override fun onSendAttempted(requestId: String) {}
        override fun onSendResult(requestId: String, outcome: CloudTurnTransportObserver.SendOutcome) {}
        override fun onTerminalReceived(requestId: String, origin: CloudTurnTransportObserver.TerminalOrigin, errorCode: String?) {}
        override fun onConnectionFailed(requestId: String, stillNeeded: Boolean) {}
    }

    private class RecordingObserver : NoopObserver() {
        val ends = CopyOnWriteArrayList<Pair<Boolean, CloudTurnTransportObserver.SocketEndDetail>>()

        override fun onConnectionEnded(requestId: String, stillNeeded: Boolean, detail: CloudTurnTransportObserver.SocketEndDetail) {
            ends.add(stillNeeded to detail)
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

    /** An ACCEPTED upgrade: onOpen's refusal branch must not fire on a stubbed handshake. */
    private fun upgradedResponse(): Response = mock {
        org.mockito.kotlin.whenever(it.code).doReturn(101)
    }

    private suspend fun awaitListener(client: CapturingOkHttpClient): Pair<WebSocketListener, WebSocket> {
        withTimeout(5_000) { while (client.listener == null) delay(10) }
        delay(200)
        return client.listener!! to client.socket!!
    }

    /** UPGRADE phase: onFailure fires before onOpen ever did; the HTTP code names the refusal. */
    @Test
    fun `a failure before the socket opened records the upgrade phase with the response code`() = runBlocking {
        val client = CapturingOkHttpClient()
        val observer = RecordingObserver()
        val transport = WebSocketCloudTurnTransport("https://example.invalid", client, observer)
        val events = CopyOnWriteArrayList<CloudRouteEvent>()
        val job = launch { transport.exchange(frame()).collect { events.add(it) } }
        val (listener, socket) = awaitListener(client)

        val upgradeResponse = mock<Response> {
            org.mockito.kotlin.whenever(it.code).doReturn(504)
        }
        listener.onFailure(socket, java.net.SocketTimeoutException("connect timed out"), upgradeResponse)
        withTimeout(5_000) { job.join() }

        assertEquals(CloudRouteEvent.Error(CloudRouteErrorCodes.CONNECTION_LOST, ""), events.lastOrNull())
        val end = observer.ends.single()
        assertTrue("the turn still needed the socket", end.first)
        assertEquals(CloudTurnTransportObserver.EndPhase.UPGRADE, end.second.phase)
        assertEquals("the refused upgrade's HTTP code must be the persisted code", 504, end.second.httpResponseCode)
        assertEquals(
            "a socket timeout cannot prove it happened during connect, so it is a generic timeout",
            CloudTurnTransportObserver.ExceptionCategory.TIMEOUT,
            end.second.exceptionCategory,
        )
        assertEquals("a socket that never opened has no frame duration", null, end.second.openToLastFrameMs)
        assertEquals("a socket that never opened has no life duration", null, end.second.openToEndMs)
    }

    /** MID-FRAME phase: frames were flowing, then the socket failed without a terminal. */
    @Test
    fun `a mid-turn failure after frames arrived records the mid-frame phase with elapsed time`() = runBlocking {
        val client = CapturingOkHttpClient()
        val observer = RecordingObserver()
        val transport = WebSocketCloudTurnTransport("https://example.invalid", client, observer)
        val events = CopyOnWriteArrayList<CloudRouteEvent>()
        val job = launch { transport.exchange(frame()).collect { events.add(it) } }
        val (listener, socket) = awaitListener(client)

        listener.onOpen(socket, upgradedResponse())
        listener.onMessage(socket, connectedJson)
        delay(150)
        listener.onFailure(socket, java.io.IOException("Connection reset"), null)
        withTimeout(5_000) { job.join() }

        assertEquals(CloudRouteEvent.Error(CloudRouteErrorCodes.CONNECTION_LOST, ""), events.lastOrNull())
        val end = observer.ends.single()
        assertTrue(end.first)
        assertEquals(CloudTurnTransportObserver.EndPhase.MID_FRAME, end.second.phase)
        assertEquals(CloudTurnTransportObserver.ExceptionCategory.IO, end.second.exceptionCategory)
        assertEquals("no peer or exception TEXT is persisted", null, end.second.httpResponseCode)
        assertEquals(null, end.second.wsCloseCode)
        assertNotNull("time from open to last frame must be recorded", end.second.openToLastFrameMs)
        assertTrue("the last frame precedes the end", end.second.openToLastFrameMs!! >= 0)
        assertNotNull("the socket's whole life must be recorded", end.second.openToEndMs)
    }

    /** BEFORE_FIRST_FRAME: the socket opened but died before any frame arrived. */
    @Test
    fun `a failure after open but before any frame records the before-first-frame phase`() = runBlocking {
        val client = CapturingOkHttpClient()
        val observer = RecordingObserver()
        val transport = WebSocketCloudTurnTransport("https://example.invalid", client, observer)
        val events = CopyOnWriteArrayList<CloudRouteEvent>()
        val job = launch { transport.exchange(frame()).collect { events.add(it) } }
        val (listener, socket) = awaitListener(client)

        listener.onOpen(socket, upgradedResponse())
        delay(100)
        listener.onFailure(socket, java.io.EOFException("EOF"), null)
        withTimeout(5_000) { job.join() }

        val end = observer.ends.single()
        assertEquals(CloudTurnTransportObserver.EndPhase.BEFORE_FIRST_FRAME, end.second.phase)
        assertEquals(CloudTurnTransportObserver.ExceptionCategory.EOF, end.second.exceptionCategory)
        assertEquals("no frame arrived, so there is no last-frame time", null, end.second.openToLastFrameMs)
        assertNotNull("the socket DID open, so its life is measurable", end.second.openToEndMs)
        assertTrue("the life is not negative", end.second.openToEndMs!! >= 0)
    }

    /** A clean server close pre-terminal carries the close code. */
    @Test
    fun `a clean server close pre-terminal records the close code`() = runBlocking {
        val client = CapturingOkHttpClient()
        val observer = RecordingObserver()
        val transport = WebSocketCloudTurnTransport("https://example.invalid", client, observer)
        val events = CopyOnWriteArrayList<CloudRouteEvent>()
        val job = launch { transport.exchange(frame()).collect { events.add(it) } }
        val (listener, socket) = awaitListener(client)

        listener.onOpen(socket, upgradedResponse())
        listener.onMessage(socket, connectedJson)
        listener.onClosed(socket, 1006, "tunnel dropped")
        withTimeout(5_000) { job.join() }

        assertEquals(CloudRouteEvent.Error(CloudRouteErrorCodes.CONNECTION_LOST, ""), events.lastOrNull())
        val end = observer.ends.single()
        assertTrue(end.first)
        assertEquals(CloudTurnTransportObserver.EndPhase.MID_FRAME, end.second.phase)
        assertEquals(1006, end.second.wsCloseCode)
        assertEquals("a clean close carries no fabricated exception", null, end.second.exceptionCategory)
    }

    /** APP-INITIATED teardown: terminate() cancels the exchange; the end is recorded as not-needed. */
    @Test
    fun `an app-initiated teardown records the end as expected teardown`() = runBlocking {
        val client = CapturingOkHttpClient()
        val observer = RecordingObserver()
        val transport = WebSocketCloudTurnTransport("https://example.invalid", client, observer)
        val job = launch { transport.exchange(frame()).collect { } }
        val (listener, socket) = awaitListener(client)

        listener.onOpen(socket, upgradedResponse())
        listener.onMessage(socket, connectedJson)
        // The app tears the exchange down (cancel), then the cancelled socket's failure arrives.
        // terminate() drops the live connection the same way production cleanup does.
        transport.terminate()
        job.cancel()
        withTimeout(5_000) { job.join() }
        delay(100)
        listener.onFailure(socket, java.io.IOException("canceled"), null)
        delay(100)

        val end = observer.ends.single()
        assertEquals("teardown is not a news failure", false, end.first)
        assertNotNull(end.second.exceptionCategory)
    }

    /** The legacy observer keeps working: the default onConnectionEnded delegates to it. */
    @Test
    fun `the default onConnectionEnded delegates to the legacy onConnectionFailed`() = runBlocking {
        val legacy = object : NoopObserver() {
            val failures = CopyOnWriteArrayList<Boolean>()
            override fun onConnectionFailed(requestId: String, stillNeeded: Boolean) {
                failures.add(stillNeeded)
            }
        }
        legacy.onConnectionEnded(
            "req-1",
            stillNeeded = true,
            detail = CloudTurnTransportObserver.SocketEndDetail(
                phase = CloudTurnTransportObserver.EndPhase.UPGRADE,
                httpResponseCode = 502,
                wsCloseCode = null,
                exceptionCategory = CloudTurnTransportObserver.ExceptionCategory.CONNECT_FAILED,
                openToLastFrameMs = null,
                openToEndMs = null,
            ),
        )
        assertEquals(listOf(true), legacy.failures)
    }

    /**
     * The ADOPTED path must measure the same way: the replayed frames count as frames, so a
     * failure after replayed traffic is MID_FRAME with real durations, not BEFORE_FIRST_FRAME.
     */
    @Test
    fun `an adopted connection that received frames then failed records mid-frame`() = runBlocking {
        val raw = Channel<RawSocketEvent>(Channel.UNLIMITED)
        val observer = RecordingObserver()
        val transport = WebSocketCloudTurnTransport(
            "https://example.invalid",
            OkHttpClient(),
            observer,
        )
        transport.dial = { _: Request, _: WebSocketListener -> throw IllegalStateException("must not dial") }
        transport.adopt(SocketCloudTurnConnection("req-1", openedAtMs = 0L, events = raw))
        // FIXED SYNTHETIC listener times, long before the replay: the durations must be exact
        // functions of these values, measuring the socket's life, not the replay's clock.
        val baseNs = 1_000_000_000_000L // arbitrary fixed point
        val openedAt = baseNs
        val frameAt = baseNs + 400_000_000L // +400 ms
        val failedAt = baseNs + 900_000_000L // +900 ms
        raw.trySend(RawSocketEvent.Opened(atNs = openedAt))
        raw.trySend(RawSocketEvent.Text(connectedJson, atNs = frameAt))
        delay(100)
        raw.trySend(
            RawSocketEvent.Failed(
                code = 0,
                message = "replay failure",
                atNs = failedAt,
                // Classified by the early listener at callback time; the replay must carry it.
                category = CloudTurnTransportObserver.ExceptionCategory.EOF,
            ),
        )

        val events = CopyOnWriteArrayList<CloudRouteEvent>()
        withTimeout(5_000) { transport.exchange(frame()).collect { events.add(it) } }

        assertEquals(CloudRouteEvent.Error(CloudRouteErrorCodes.CONNECTION_LOST, ""), events.lastOrNull())
        val end = observer.ends.single()
        assertTrue(end.first)
        assertEquals(
            "replayed frames are frames: the stream was established",
            CloudTurnTransportObserver.EndPhase.MID_FRAME,
            end.second.phase,
        )
        assertEquals(
            "the replayed failure carries the category the early listener classified",
            CloudTurnTransportObserver.ExceptionCategory.EOF,
            end.second.exceptionCategory,
        )
        assertEquals("the Failed code, when real, is the persisted code", null, end.second.httpResponseCode)
        assertEquals(
            "the last-frame duration is the exact ORIGINAL callback gap, not the replay gap",
            400L,
            end.second.openToLastFrameMs,
        )
        assertEquals(
            "the socket's life is measured to the ORIGINAL failure stamp, exactly",
            900L,
            end.second.openToEndMs,
        )
    }

    /**
     * The REAL early listener must classify its own failure: a refusal recorded by
     * SocketOpeningEarlyConnections.onFailure keeps its category through adoption and replay,
     * not just when a test hand-inserts a pre-classified event into the channel.
     */
    @Test
    fun `the early listener's refusal keeps its category through adoption and replay`() = runBlocking {
        val early = SocketOpeningEarlyConnections(
            baseUrl = { "https://example.invalid" },
            now = { 0L },
            okHttpClient = OkHttpClient(),
        )
        val listeners = CopyOnWriteArrayList<WebSocketListener>()
        val fakeSocket = mock<WebSocket>()
        early.dialSocket = { _, listener ->
            listeners.add(listener)
            fakeSocket
        }
        // Production's actual handoff: open, then takeFor while the handle is LIVE. It returns
        // the same connection the listener writes into, and proves the handoff path itself.
        early.opener.openFor("tag-early")
        val connection = early.opener.takeFor("tag-early") as SocketCloudTurnConnection

        val observer = RecordingObserver()
        val transport = WebSocketCloudTurnTransport(
            "https://example.invalid",
            OkHttpClient(),
            observer,
        )
        transport.dial = { _: Request, _: WebSocketListener -> throw IllegalStateException("must not dial") }
        transport.adopt(connection)
        // Fire the REAL listener's failure at the adopted socket BEFORE collecting: a refused
        // upgrade buffered in the channel, replayed to the exchange in order. No sleeps needed.
        val upgradeResponse = mock<Response> {
            org.mockito.kotlin.whenever(it.code).doReturn(502)
        }
        listeners.single().onFailure(fakeSocket, java.net.ConnectException("Connection refused"), upgradeResponse)

        val events = CopyOnWriteArrayList<CloudRouteEvent>()
        withTimeout(5_000) { transport.exchange(frame()).collect { events.add(it) } }

        assertEquals(CloudRouteEvent.Error(CloudRouteErrorCodes.CONNECTION_LOST, ""), events.lastOrNull())
        val end = observer.ends.single()
        assertEquals(CloudTurnTransportObserver.EndPhase.UPGRADE, end.second.phase)
        assertEquals("the refused upgrade's HTTP code survives the replay", 502, end.second.httpResponseCode)
        assertEquals(
            "the category the REAL listener classified survives adoption and replay",
            CloudTurnTransportObserver.ExceptionCategory.CONNECT_FAILED,
            end.second.exceptionCategory,
        )
    }

    /**
     * The end detail must be SAFE to persist: no peer close reason, no exception message, no
     * local path text. The transport-facing guard is the detail data class itself; this control
     * proves the trace-visible fields carry none of the message text from the failure.
     */
    @Test
    fun `no peer or exception text survives into the end detail`() = runBlocking {
        val client = CapturingOkHttpClient()
        val observer = RecordingObserver()
        val transport = WebSocketCloudTurnTransport("https://example.invalid", client, observer)
        val job = launch { transport.exchange(frame()).collect { } }
        val (listener, socket) = awaitListener(client)

        listener.onOpen(socket, upgradedResponse())
        listener.onMessage(socket, connectedJson)
        listener.onFailure(
            socket,
            java.io.IOException("secret /Users/dev/local/path leaked"),
            null,
        )
        withTimeout(5_000) { job.join() }

        val end = observer.ends.single()
        val persisted = listOfNotNull(
            end.second.exceptionCategory?.name,
            end.second.httpResponseCode?.toString(),
            end.second.wsCloseCode?.toString(),
        )
        assertTrue(
            "no message text may survive: $persisted",
            persisted.none { it.contains("secret") || it.contains("/Users") || it.contains("leaked") },
        )
    }
}
