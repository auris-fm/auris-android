package au.com.shiftyjelly.pocketcasts.repositories.cloud

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import timber.log.Timber

/**
 * Runs a turn over a WebSocket: connect, send the authentication frame as the first message, then
 * emit the server's frames as [CloudRouteEvent]s.
 *
 * Binary frames are audio in the negotiated codec. Text frames carry the event vocabulary, decoded
 * by their `type` discriminator through the shared [CloudRouteJson] adapters.
 */
class WebSocketCloudTurnTransport(
    private val baseUrl: String,
    private val okHttpClient: OkHttpClient,
    private val observer: CloudTurnTransportObserver? = null,
    /**
     * Called with the protocol's terms_outdated refusal code, when a turn is refused because the
     * account has not accepted the current terms. The app starts the hold and raises the
     * updated-terms notice from this callback (docs/specs/accounts.md#accounts); null leaves the
     * refusal as an ordinary terminal error.
     */
    private val onTermsOutdated: (() -> Unit)? = null,
) : CloudTurnTransport {

    // Dial the route socket. The default is a plain dial. A turn adopting an early connection
    // supplies one instead, which is what lets the socket outlive the collection that will consume
    // it.
    internal var dial: (Request, WebSocketListener) -> WebSocket = { request, listener ->
        okHttpClient.newWebSocket(request, listener)
    }

    /**
     * A connection opened before this turn existed, to consume instead of dialling.
     *
     * Consume-once: reading clears it, so the same socket can never be handed to two turns.
     */
    private val adopted = java.util.concurrent.atomic.AtomicReference<CloudTurnConnection?>(null)

    /** Offer [connection] to the next exchange. */
    internal fun adopt(connection: CloudTurnConnection) {
        adopted.set(connection)
    }

    // The send function of the socket this transport is CURRENTLY running, set when the
    // connection opens (dialled) or the adopted send is first used, and cleared when the
    // exchange tears the socket down. Null means no live socket: the interrupt fact cannot
    // travel on this turn and becomes a pending report instead.

    /**
     * The LIVE connection's operations, bound together: the send the interrupt uses and the
     * close termination uses are the SAME socket's operations, dialled or adopted. Whichever
     * path installed them, one reference answers both questions — so termination can never
     * close a different socket than the one the interrupt was sent on, and neither operation
     * can be lost by clearing a field before its pair is read.
     */
    private val liveConnection = java.util.concurrent.atomic.AtomicReference<LiveConnection?>(null)

    /** One live socket's operations: the interrupt's send, and the close the refusal path needs. */
    private class LiveConnection(val send: (String) -> Boolean, val close: () -> Unit)

    override fun sendInterrupt(requestId: String, playbackPositionMs: Long?): Boolean {
        val send = liveConnection.get()?.send ?: return false
        return send(CloudRouteJson.interruptAdapter.toJson(CloudTurnFrame.Interrupt(requestId, playbackPositionMs)))
    }

    override fun terminate() {
        // Take the whole connection at once: the close runs on the SAME socket the interrupt
        // would have used, and a later send finds no live connection.
        liveConnection.getAndSet(null)?.close()
    }

    override fun exchange(frame: CloudTurnFrame): Flow<CloudRouteEvent> = callbackFlow {
        // Use a large bounded channel (4096 events) so the WebSocket listener can
        // buffer frames without silently dropping them. With an unbounded channel,
        // events would accumulate indefinitely if the collector is gone; with a
        // bounded channel, we either deliver or fail the turn explicitly.
        val channel = Channel<CloudRouteEvent>(4096)

        val offeredCodecs = (frame as CloudTurnFrame.Authenticate).codecs
        val negotiatedCodec = AtomicReference<String?>(null)
        // A socket failure is only news about a turn that is still waiting for one. These two
        // record the ways a turn stops waiting: the server sent its terminal, or the collector
        // went away and cancelled the exchange. After either, the socket is being closed because
        // the turn does not need it, and a close coming back through onFailure is teardown.
        val terminalArrived = java.util.concurrent.atomic.AtomicBoolean(false)
        val exchangeCancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        // Where the socket was when it died, for the persisted end detail. The open time is taken
        // from the FIRST of onOpen or the adopted replay; the last-frame time moves with every
        // frame the turn receives. Both are absent until those things happen, which is exactly how
        // an end "before the first frame" is recognised.
        val socketOpenedAtNs = java.util.concurrent.atomic.AtomicLong(OPENER_UNKNOWN)
        val lastFrameAtNs = java.util.concurrent.atomic.AtomicLong(OPENER_UNKNOWN)
        fun clockNs() = System.nanoTime()

        // [atNs] is the moment the event actually happened on the socket. A dialled callback
        // passes its own time; an adopted replay passes the ORIGINAL callback's time, so a
        // duration never measures how long the turn waited to be replayed.
        fun noteOpened(atNs: Long = clockNs()) {
            socketOpenedAtNs.compareAndSet(OPENER_UNKNOWN, atNs)
        }
        fun noteFrame(atNs: Long = clockNs()) {
            lastFrameAtNs.set(atNs)
        }
        val endRecorded = java.util.concurrent.atomic.AtomicBoolean(false)
        fun recordEnd(requestId: String, stillNeeded: Boolean, detail: CloudTurnTransportObserver.SocketEndDetail) {
            // ONE end per exchange: the first callback that says the socket ended fixes the detail.
            // Later teardown callbacks are consequences of that end, not new facts.
            if (endRecorded.compareAndSet(false, true)) {
                observer?.onConnectionEnded(requestId, stillNeeded, detail)
            }
        }

        // Durations are DERIVED, never fabricated: a failure during the upgrade has no socket life
        // to measure, and only a received frame can give a last-frame time. The END time comes
        // from the callback that reported the end (its own, or the adopted event's original
        // stamp), so an adopted replay measures the socket, not the replay.
        fun endDetail(
            httpResponseCode: Int? = null,
            wsCloseCode: Int? = null,
            exception: Throwable? = null,
            exceptionCategory: CloudTurnTransportObserver.ExceptionCategory? = null,
            endAtNs: Long = clockNs(),
        ) = CloudTurnTransportObserver.SocketEndDetail(
            phase = when {
                socketOpenedAtNs.get() == OPENER_UNKNOWN -> CloudTurnTransportObserver.EndPhase.UPGRADE
                lastFrameAtNs.get() == OPENER_UNKNOWN -> CloudTurnTransportObserver.EndPhase.BEFORE_FIRST_FRAME
                else -> CloudTurnTransportObserver.EndPhase.MID_FRAME
            },
            httpResponseCode = httpResponseCode,
            wsCloseCode = wsCloseCode,
            // The CATEGORY only. An exception message and a close reason are peer- or
            // environment-supplied text; a support bundle must not carry either.
            exceptionCategory = exceptionCategory ?: CloudTurnTransportObserver.ExceptionCategory.of(exception),
            openToLastFrameMs = if (socketOpenedAtNs.get() == OPENER_UNKNOWN || lastFrameAtNs.get() == OPENER_UNKNOWN) {
                null
            } else {
                (lastFrameAtNs.get() - socketOpenedAtNs.get()) / 1_000_000
            },
            openToEndMs = if (socketOpenedAtNs.get() == OPENER_UNKNOWN) null else (endAtNs - socketOpenedAtNs.get()) / 1_000_000,
        )
        // Built only when this exchange dials. An adopted exchange has no use for it: the socket
        // and its upgrade request already exist, and building one here would pretend the early
        // open had not happened.

        // The ONE authentication send both paths use: encode, observe, send, observe the outcome.
        // The dialled socket sends from its listener's onOpen; an adopted connection has no onOpen
        // of its own any more, so its exchange sends through this same helper — the two paths
        // cannot drift.
        fun sendAuthFrame(requestId: String, send: (String) -> Boolean) {
            val json: String
            try {
                json = frame.toJson()
            } catch (encodeFailure: Exception) {
                // Encode failure — send was never attempted. Record bounded outcome and propagate.
                Timber.w(encodeFailure, "Cloud route auth frame encode failed")
                observer?.onSendResult(requestId, CloudTurnTransportObserver.SendOutcome.ENCODE_FAILED)
                emitTerminal(
                    channel,
                    CloudRouteEvent.Error(code = CloudRouteErrorCodes.CONNECTION_LOST, message = ""),
                    terminalArrived,
                )
                return
            }
            val sent: Boolean
            try {
                observer?.onSendAttempted(requestId)
                sent = send(json)
            } catch (sendThrow: Exception) {
                // Send threw — distinct from encode failure and false-return rejection.
                Timber.w(sendThrow, "Cloud route auth frame send threw")
                observer?.onSendResult(requestId, CloudTurnTransportObserver.SendOutcome.SEND_THREW)
                emitTerminal(
                    channel,
                    CloudRouteEvent.Error(code = CloudRouteErrorCodes.CONNECTION_LOST, message = ""),
                    terminalArrived,
                )
                return
            }
            observer?.onSendResult(
                requestId,
                if (sent) CloudTurnTransportObserver.SendOutcome.ACCEPTED else CloudTurnTransportObserver.SendOutcome.REJECTED,
            )
        }

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val requestId = frame.requestId
                if (response.code != 101) {
                    Timber.w("Cloud route WebSocket rejected: %d %s", response.code, response.message)
                    // Handshake rejected — socket opened but upgrade refused. Not a send rejection
                    // because send was never attempted. This is always news: the turn is waiting
                    // for a handshake it will never get.
                    recordEnd(
                        requestId,
                        stillNeeded = true,
                        detail = endDetail(httpResponseCode = response.code),
                    )
                    emitTerminal(
                        channel,
                        CloudRouteEvent.Error(
                            code = CloudRouteErrorCodes.CONNECTION_LOST,
                            message = "",
                        ),
                        terminalArrived,
                    )
                    return
                }
                noteOpened()
                observer?.onSocketOpened(requestId)
                liveConnection.set(LiveConnection(webSocket::send, webSocket::cancel))
                sendAuthFrame(requestId) { json -> webSocket.send(json) }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                noteFrame()
                val codec = negotiatedCodec.get()
                if (codec == null) {
                    emitTerminal(channel, CloudRouteEvent.Error(CloudRouteErrorCodes.INVALID_RESPONSE, ""), terminalArrived)
                    return
                }
                emitOrFail(channel, CloudRouteEvent.AudioFrame(codec = codec, bytes = bytes.toByteArray()))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                noteFrame()
                acceptText(text)
            }

            // Shared by the dialled socket and the adopted replay, so the two paths cannot drift:
            // decoding and handshake validation happen in exactly one place. `webSocket` is unused
            // because every branch works through `channel`.
            fun acceptText(text: String) {
                val event = CloudRouteEvents.decode(text)
                if (event == null) {
                    // The `type` token is the one thing a failed decode can still name
                    // safely: a dropped action frame must be distinguishable from a
                    // dropped done frame in the persisted log.
                    Timber.w("Cloud route frame could not be decoded type=%s", CloudRouteEvents.typeOf(text))
                    // PERSISTED support log, not just debug logcat: a dropped action frame must be
                    // distinguishable from a dropped done frame there too. Only the bounded type
                    // token passes — never the frame itself.
                    observer?.onTerminalReceived(
                        frame.requestId,
                        CloudTurnTransportObserver.TerminalOrigin.LOCAL_PARSE_ERROR,
                        CloudRouteEvents.typeOf(text),
                    )
                    emitTerminal(
                        channel,
                        CloudRouteEvent.Error(code = CloudRouteErrorCodes.INVALID_RESPONSE, message = ""),
                        terminalArrived,
                    )
                } else if (event is CloudRouteEvent.Error && event.code == CloudRouteErrorCodes.TERMS_OUTDATED) {
                    // The turn is refused because the account has not accepted the current
                    // terms: raise the hold and the notice before the terminal lands, so the
                    // consumer sees the hold already started when it handles the error.
                    onTermsOutdated?.invoke()
                    emitTerminal(channel, event, terminalArrived)
                } else if (event is CloudRouteEvent.Connected) {
                    // The handshake is where the negotiated codec arrives; binary frames carry it.
                    if (event.codec !in offeredCodecs || !negotiatedCodec.compareAndSet(null, event.codec)) {
                        emitTerminal(channel, CloudRouteEvent.Error(CloudRouteErrorCodes.INVALID_RESPONSE, ""), terminalArrived)
                    } else {
                        emitOrFail(channel, event)
                    }
                } else if (negotiatedCodec.get() == null && event !is CloudRouteEvent.Error) {
                    // An Error is EXEMPT from the codec precondition. A refused turn is never
                    // admitted, so it never receives `connected` and no codec is ever negotiated --
                    // requiring one here would replace the server's own refusal code with
                    // invalid_response and lose the cause the turn failed for.
                    emitTerminal(channel, CloudRouteEvent.Error(CloudRouteErrorCodes.INVALID_RESPONSE, ""), terminalArrived)
                } else {
                    // Server-originated terminal: record at actual decode point.
                    if (event is CloudRouteEvent.Done) {
                        val outcome = if (event.outcome == CloudRouteEvent.Outcome.Completed) "done" else "interrupted"
                        observer?.onTerminalReceived(
                            frame.requestId,
                            CloudTurnTransportObserver.TerminalOrigin.SERVER_DONE,
                            outcome,
                        )
                    } else if (event is CloudRouteEvent.Error) {
                        observer?.onTerminalReceived(
                            frame.requestId,
                            CloudTurnTransportObserver.TerminalOrigin.SERVER_ERROR,
                            event.code,
                        )
                    }
                    if (event is CloudRouteEvent.Done || event is CloudRouteEvent.Error) {
                        terminalArrived.set(true)
                    }
                    // ONLY a server terminal ends the turn: Done/Error enqueue then finish the
                    // channel so the consumer drains in order and the flow completes. emitOrFail
                    // alone would leave the channel open and the collector suspended forever (the
                    // sink hangs after selection); closing on a NONterminal frame would truncate a
                    // healthy streamed answer mid-flight, so those keep emitOrFail.
                    if (event is CloudRouteEvent.Done || event is CloudRouteEvent.Error) {
                        emitTerminal(channel, event, terminalArrived)
                    } else {
                        emitOrFail(channel, event)
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val requestId = frame.requestId
                Timber.w(t, "Cloud route socket failed")
                // A close after the terminal or after cancellation is the teardown this exchange
                // asked for, not a connection the turn lost.
                recordEnd(
                    requestId,
                    stillNeeded = !terminalArrived.get() && !exchangeCancelled.get(),
                    detail = endDetail(httpResponseCode = response?.code, exception = t),
                )
                emitTerminal(
                    channel,
                    CloudRouteEvent.Error(code = CloudRouteErrorCodes.CONNECTION_LOST, message = ""),
                    terminalArrived,
                )
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                // A close AFTER the server's terminal, or after this exchange stopped collecting,
                // is the teardown we asked for. Finishing the channel there lets the consumer drain
                // what it has and end the flow.
                if (terminalArrived.get() || exchangeCancelled.get()) {
                    channel.close()
                    return
                }
                // Otherwise the stream ended mid-turn with neither Done nor Error. Ending the flow
                // silently would leave the sink with no outcome at all -- it assigns one only in
                // those two branches -- so the user hears nothing after asking something. Report
                // the same loss a socket failure reports, enqueued behind everything already sent,
                // and tell the observer: support reads the persisted trace, and this outage is
                // indistinguishable from a server refusal there unless it is recorded.
                noteOpened()
                recordEnd(
                    frame.requestId,
                    stillNeeded = true,
                    // A clean close is the peer's close: its CODE is the fact. No synthetic
                    // exception, and no close reason text (peer-supplied).
                    detail = endDetail(wsCloseCode = code),
                )
                emitTerminal(
                    channel,
                    CloudRouteEvent.Error(code = CloudRouteErrorCodes.CONNECTION_LOST, message = ""),
                    terminalArrived,
                )
            }
        }

        // A connection opened for this utterance BEFORE the turn existed is consumed instead of
        // dialled. It was opened early so the handshake could overlap the endpoint wait; dialling
        // again here would hand back the latency the optimisation exists to save.
        //
        // Its listener has been writing undecoded events since before this turn existed, so they
        // are replayed into THIS exchange's channel: decoding stays in one place, and the adopted
        // path cannot drift from the dialled one. They are buffered because the socket can open,
        // fail or close in the window between the early open and this turn adopting it.
        val early = adopted.getAndSet(null)
        // Built only when this exchange dials: an adopted exchange already has its socket and its
        // upgrade request, so it has no use for one.
        val socket: WebSocket? = if (early != null) {
            null
        } else {
            dial(
                Request.Builder().url(baseUrl.trimEnd('/') + ROUTE_PATH).build(),
                listener,
            )
        }
        val replayJob = early?.let { connection ->
            // An early connection's exchange owns the socket the moment it adopts it. The first
            // frame is this exchange's job now: sent immediately when the open is already buffered,
            // otherwise the moment the open arrives. After adoption every event is forwarded —
            // binary included, because audio after the handshake is the turn's payload — and only
            // PRE-adoption failures or closes end the turn, replayed exactly as the dialled
            // listener would have reported them.
            connection.events?.let { events ->
                launch {
                    var authSent = false
                    fun ensureAuthSent() {
                        if (authSent) return
                        authSent = true
                        liveConnection.set(LiveConnection(connection::send) { connection.close() })
                        sendAuthFrame(frame.requestId) { json -> connection.send(json) }
                    }
                    for (raw in events) {
                        when (raw) {
                            // Through the same handler the dialled socket uses, so the adopted
                            // path gets identical handshake validation instead of its own copy.
                            is RawSocketEvent.Text -> {
                                noteFrame(raw.atNs ?: clockNs())
                                listener.acceptText(raw.text)
                            }

                            // The dialled path reports the open from its own onOpen. An adopted
                            // socket has already opened — that is the whole point of opening it
                            // early — so no onOpen will ever arrive for it. Reporting it here is
                            // what makes "the socket is open" observable on the path whose entire
                            // reason to exist is that the socket is open before the turn starts.
                            is RawSocketEvent.Opened -> {
                                noteOpened(raw.atNs ?: clockNs())
                                observer?.onSocketOpened(frame.requestId)
                                ensureAuthSent()
                            }

                            // Post-adoption binary is audio, not a protocol violation: same
                            // negotiated-codec guard the dialled listener applies.
                            is RawSocketEvent.Binary -> {
                                noteFrame(raw.atNs ?: clockNs())
                                val codec = negotiatedCodec.get()
                                if (codec == null) {
                                    emitTerminal(channel, CloudRouteEvent.Error(CloudRouteErrorCodes.INVALID_RESPONSE, ""), terminalArrived)
                                } else {
                                    emitOrFail(channel, CloudRouteEvent.AudioFrame(codec = codec, bytes = raw.bytes))
                                }
                            }

                            is RawSocketEvent.Failed -> {
                                recordEnd(
                                    frame.requestId,
                                    stillNeeded = !terminalArrived.get() && !exchangeCancelled.get(),
                                    detail = endDetail(httpResponseCode = raw.code.takeIf { it != 0 }, exceptionCategory = raw.category, endAtNs = raw.atNs ?: clockNs()),
                                )
                                channel.trySend(CloudRouteEvent.Error(CloudRouteErrorCodes.CONNECTION_LOST, ""))
                                channel.close()
                                return@launch
                            }

                            is RawSocketEvent.Closed -> {
                                // Same rule as the dialled listener's onClosed: a close after the
                                // terminal is teardown, a close before it ended the turn without an
                                // answer and must be reported, not swallowed into silence.
                                if (terminalArrived.get() || exchangeCancelled.get()) {
                                    channel.close()
                                } else {
                                    recordEnd(
                                        frame.requestId,
                                        stillNeeded = true,
                                        detail = endDetail(wsCloseCode = raw.code, endAtNs = raw.atNs ?: clockNs()),
                                    )
                                    emitTerminal(
                                        channel,
                                        CloudRouteEvent.Error(CloudRouteErrorCodes.CONNECTION_LOST, ""),
                                        terminalArrived,
                                    )
                                }
                                return@launch
                            }
                        }
                    }
                }
            } ?: run {
                // No replayable events (a handle that owns no socket buffer): the open has
                // already happened by construction, so the exchange sends now — and reports the
                // open, for the same reason the replay path does. This socket will never issue
                // an onOpen of its own.
                launch {
                    noteOpened()
                    observer?.onSocketOpened(frame.requestId)
                    liveConnection.set(LiveConnection(connection::send) { connection.close() })
                    sendAuthFrame(frame.requestId) { json -> connection.send(json) }
                }
            }
        }

        // Launch collection BEFORE awaitClose so it runs concurrently with the
        // cancelled, so any code after it would not execute while the socket
        // is active. The launched job forwards channel events to the flow,
        // and is cancelled when the flow is cancelled (which also cancels the
        // socket via the awaitClose cleanup).
        val collectionJob = launch {
            try {
                channel.consumeEach { event ->
                    val result = trySend(event)
                    if (result.isFailure) {
                        // Propagate failure to the callbackFlow so the consumer
                        // receives an observable terminal failure rather than
                        // silently losing the event. The flow will close with
                        // this exception.
                        close(
                            result.exceptionOrNull() ?: RuntimeException(
                                "Cloud route: callbackFlow buffer full, dropping event ${event::class.simpleName}",
                            ),
                        )
                    }
                }
                // The channel is finished (a terminal event ended the turn, or the socket closed):
                // every buffered frame has now been forwarded, so the flow can end. Closing here
                // rather than from the listener is what keeps the terminal event from being
                // cancelled before the consumer forwards it.
                close()
            } catch (_: CancellationException) {
                // Normal cancellation — the flow was cancelled.
            } catch (e: Exception) {
                Timber.w(e, "Cloud route collection failed")
                close(e)
            }
        }

        awaitClose {
            // From here the turn has stopped collecting, so any close the socket reports is this
            // teardown coming back through the listener rather than a connection it lost.
            exchangeCancelled.set(true)
            // The socket stops being an interrupt path the moment the exchange tears it down;
            // a late onset during buffered playback is path 2 of the contract, not path 1.
            liveConnection.set(null)
            // An adopted socket belongs to ITS EXCHANGE once adopted: completion, error and
            // cancellation all close it here, so a finished turn can never leave a socket open.
            // Before adoption it belongs to its connection, whose own bookkeeping closes it.
            socket?.cancel()
            early?.close()
            replayJob?.cancel()
            collectionJob.cancel()
        }
    }

    /**
     * Emit an event or fail the turn if the channel is full.
     *
     * With a bounded channel (4096 events), a full channel means the collector
     * is genuinely overwhelmed — not just slow. In that case, we send an error
     * to terminate the turn rather than silently losing the frame.
     *
     * If even the error can't be delivered, we close the channel to signal
     * termination to any pending receivers.
     */
    // End the turn: enqueue [event] behind everything already sent, then let the SINGLE consumer
    // forward it in order and close the flow once the channel drains.
    //
    // The terminal event must not be sent straight to the flow: it would jump ahead of frames still
    // sitting in the channel, and the sink would see an error before the audio that preceded it.
    // It also must not rely on close() alone: close() cancels the consumer, so an event merely
    // buffered before it can be cancelled undelivered and the turn completes with NO error in it --
    // which the sink renders as silence. Enqueuing it and finishing the channel gives both ordering
    // and delivery, because the consumer, not the caller, decides when the flow ends.
    private fun ProducerScope<CloudRouteEvent>.emitTerminal(
        channel: Channel<CloudRouteEvent>,
        event: CloudRouteEvent,
        terminalArrived: java.util.concurrent.atomic.AtomicBoolean,
    ) {
        // This turn has its ending, whoever produced it. A server terminal is recorded at its
        // decode point; a LOCAL one (rejected handshake, undecodable frame, lost connection) is
        // recorded here, so a close arriving afterwards is recognised as teardown instead of a
        // second loss competing for a channel that is already finished.
        terminalArrived.set(true)
        val result = channel.trySend(event)
        if (result.isFailure) {
            // The terminal event could not be enqueued, so closing normally would end the turn with
            // the reason for ending it lost -- the sink turns a missing error into silence. Close
            // with the CAUSE instead: the consumer surfaces it as a thrown failure, which the sink
            // can act on, and correctness no longer depends on which buffer filled first.
            Timber.w(
                "Cloud route: terminal event could not be enqueued, failing the turn — %s",
                event::class.simpleName,
            )
            channel.close(
                IllegalStateException(
                    "Cloud route: channel full, could not deliver terminal " +
                        "${event::class.simpleName}",
                ),
            )
            return
        }
        channel.close()
    }

    private fun emitOrFail(channel: Channel<CloudRouteEvent>, event: CloudRouteEvent) {
        val result = channel.trySend(event)
        if (result.isFailure) {
            Timber.w("Cloud route: channel full, terminating turn — dropped event %s", event::class.simpleName)
            // Try to send a CONNECTION_LOST error to terminate the turn.
            // If this also fails, close the channel to signal termination.
            val errorResult = channel.trySend(
                CloudRouteEvent.Error(code = CloudRouteErrorCodes.CONNECTION_LOST, message = ""),
            )
            if (errorResult.isFailure) {
                channel.close()
            }
        }
    }

    private fun CloudTurnFrame.toJson(): String = when (this) {
        is CloudTurnFrame.Authenticate -> CloudRouteJson.authenticateAdapter.toJson(this)
        is CloudTurnFrame.Interrupt -> CloudRouteJson.interruptAdapter.toJson(this)
    }

    internal companion object {
        /** The socket has not opened yet: an end in this state ended during the upgrade. */
        private const val OPENER_UNKNOWN = Long.MAX_VALUE

        const val ROUTE_PATH = "/api/v1/cloud/route"
    }
}
