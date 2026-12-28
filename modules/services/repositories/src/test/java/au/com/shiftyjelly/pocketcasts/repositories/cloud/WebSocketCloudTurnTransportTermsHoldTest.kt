package au.com.shiftyjelly.pocketcasts.repositories.cloud

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * The terms refusal (docs/specs/accounts.md#accounts): when the route answers a turn with the
 * `terms_outdated` error code, the transport fires its callback BEFORE the terminal lands — the
 * hold must already be started when the consumer handles the error — and other error codes
 * never fire it.
 */
class WebSocketCloudTurnTransportTermsHoldTest {

    /** Same capture pattern as the refusal test: the transport's real listener, real wiring. */
    private class CapturingOkHttpClient : okhttp3.OkHttpClient() {
        var listener: WebSocketListener? = null
            private set
        var socket: WebSocket? = null
            private set

        val sendCalls = java.util.concurrent.CopyOnWriteArrayList<String>()

        override fun newWebSocket(request: okhttp3.Request, listener: WebSocketListener): WebSocket {
            this.listener = listener
            return mock<WebSocket>().also { socket ->
                org.mockito.kotlin.whenever(socket.send(org.mockito.kotlin.any<String>())).thenAnswer { inv ->
                    sendCalls += inv.getArgument<String>(0)
                    true
                }
                this.socket = socket
            }
        }
    }

    private fun frame(requestId: String = "req-terms") = CloudTurnFrame.Authenticate(
        conversationId = "11111111-1111-4111-8111-111111111111",
        conversationMode = CloudConversationMode.Create,
        accessToken = "token",
        requestId = requestId,
        request = "play something",
        context = CloudRouteContext(),
        capabilities = emptyList(),
        codecs = listOf("opus@48k"),
        routeHint = null,
    )

    private fun upgrading(): Response = mock<Response>().also { whenever(it.code).thenReturn(101) }

    @Test
    fun `a terms_outdated refusal fires the callback before the terminal`() = runBlocking {
        val client = CapturingOkHttpClient()
        val fired = AtomicInteger(0)
        val terminalRecorded = AtomicBoolean(false)
        // Read INSIDE the callback: 0 proves the callback ran before onTerminalReceived.
        val terminalSeenByCallback = AtomicInteger(-1)
        val transport = WebSocketCloudTurnTransport(
            "https://example.invalid",
            client,
            observer = object : CloudTurnTransportObserver {
                override fun onAuthResolved(requestId: String, outcome: CloudTurnTransportObserver.AuthOutcome) {}
                override fun onSocketOpened(requestId: String) {}
                override fun onSendAttempted(requestId: String) {}
                override fun onSendResult(requestId: String, outcome: CloudTurnTransportObserver.SendOutcome) {}
                override fun onTerminalReceived(requestId: String, origin: CloudTurnTransportObserver.TerminalOrigin, errorCode: String?) {
                    terminalRecorded.set(true)
                }
                override fun onConnectionFailed(requestId: String, stillNeeded: Boolean) {}
            },
            onTermsOutdated = {
                terminalSeenByCallback.set(if (terminalRecorded.get()) 1 else 0)
                fired.incrementAndGet()
            },
        )

        withTimeout(10_000) {
            val job = launch { transport.exchange(frame()).collect { } }
            while (client.listener == null) delay(10)
            client.listener!!.onOpen(client.socket!!, upgrading())
            while (client.sendCalls.isEmpty()) delay(10)
            val l = client.listener!!
            val sock = client.socket!!
            l.onMessage(sock, """{"type":"error","code":"terms_outdated","message":""}""")
            delay(200)
            job.cancel()
        }

        assertEquals("the callback fired exactly once", 1, fired.get())
        assertEquals("the callback ran before the terminal was recorded", 0, terminalSeenByCallback.get())
    }

    @Test
    fun `other error codes never fire the callback`() = runBlocking {
        val client = CapturingOkHttpClient()
        val fired = AtomicInteger(0)
        val transport = WebSocketCloudTurnTransport(
            "https://example.invalid",
            client,
            onTermsOutdated = { fired.incrementAndGet() },
        )

        withTimeout(10_000) {
            val job = launch { transport.exchange(frame()).collect { } }
            while (client.listener == null) delay(10)
            client.listener!!.onOpen(client.socket!!, upgrading())
            while (client.sendCalls.isEmpty()) delay(10)
            val l = client.listener!!
            val sock = client.socket!!
            l.onMessage(sock, """{"type":"error","code":"limit_exceeded","message":""}""")
            delay(200)
            job.cancel()
        }

        assertEquals("a limit refusal is not a terms refusal", 0, fired.get())
    }
}
