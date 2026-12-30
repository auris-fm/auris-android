package au.com.shiftyjelly.pocketcasts.repositories.cloud

import kotlinx.coroutines.flow.Flow

/**
 * The connection a turn runs over, as a seam rather than a socket.
 *
 * OkHttp's MockWebServer has no WebSocket-upgrade support, so the socket mechanics cannot be driven
 * from the unit suite. This interface keeps the frame *contents* — the authentication frame, the
 * binary audio frames, the event vocabulary — under test, and leaves the upgrade handshake to the
 * implementation.
 */
interface CloudTurnTransport {
    /** Send [frame] and emit everything the server sends back, in order. */
    fun exchange(frame: CloudTurnFrame): Flow<CloudRouteEvent>

    /**
     * Send the interruption contract's mid-turn `interrupt` frame for [requestId] on the turn
     * socket this transport is currently running. Returns false when no live socket exists —
     * the turn's terminal has already torn it down — and the caller then keeps the fact as a
     * pending report for the next authentication frame instead (path 2 of the contract).
     */
    fun sendInterrupt(requestId: String, playbackPositionMs: Long?): Boolean = false

    /**
     * Terminate the transport's live connection. The interruption contract requires it on the
     * failure paths: a refused interrupt or a settlement that never arrives must end the old
     * transport rather than leave it open. Safe when no live socket exists.
     */
    fun terminate() {}
}
