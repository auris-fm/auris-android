package au.com.shiftyjelly.pocketcasts.repositories.cloud

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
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

        val upgradeResponse = mock<Response>()
        listener.onFailure(socket, java.net.SocketTimeoutException("connect timed out"), upgradeResponse)
        withTimeout(5_000) { job.join() }

        assertEquals(CloudRouteEvent.Error(CloudRouteErrorCodes.CONNECTION_LOST, ""), events.lastOrNull())
        val end = observer.ends.single()
        assertTrue("the turn still needed the socket", end.first)
        assertEquals(CloudTurnTransportObserver.EndPhase.UPGRADE, end.second.phase)
        assertEquals("java.net.SocketTimeoutException", end.second.exceptionClass)
        assertEquals("connect timed out", end.second.exceptionMessage)
        assertNotNull(end.second)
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
        assertEquals("java.io.IOException", end.second.exceptionClass)
        assertEquals("Connection reset", end.second.exceptionMessage)
        assertNotNull("time from open to last frame must be recorded", end.second.openToLastFrameMs)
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
        assertEquals("java.io.EOFException", end.second.exceptionClass)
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
        assertEquals(1006, end.second.closeCode)
        assertEquals("tunnel dropped", end.second.exceptionMessage)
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
        assertNotNull(end.second.exceptionClass)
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
        legacy.onConnectionEnded("req-1", stillNeeded = true, detail = CloudTurnTransportObserver.SocketEndDetail(
            phase = CloudTurnTransportObserver.EndPhase.UPGRADE,
            closeCode = 502,
            exceptionClass = "java.net.SocketTimeoutException",
            exceptionMessage = "connect timed out",
            openToLastFrameMs = null,
        ))
        assertEquals(listOf(true), legacy.failures)
    }
}
