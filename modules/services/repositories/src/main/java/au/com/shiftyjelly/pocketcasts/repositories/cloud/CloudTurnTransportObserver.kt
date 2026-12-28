package au.com.shiftyjelly.pocketcasts.repositories.cloud

/**
 * Observes actual transport callbacks during a cloud turn.
 *
 * Status and reason codes only — no tokens, headers, or raw payloads.
 * All string codes are bounded/allowlisted before persistence.
 */
interface CloudTurnTransportObserver {
    /** Bounded auth outcome. */
    enum class AuthOutcome { RESOLVED, MISSING_TOKEN }

    /** Bounded send outcome. Distinguishes encode failure from send rejection from throw. */
    enum class SendOutcome { ACCEPTED, REJECTED, ENCODE_FAILED, SEND_THREW }

    /** Bounded terminal origin. */
    enum class TerminalOrigin { SERVER_DONE, SERVER_ERROR, LOCAL_CONNECTION_FAILED, LOCAL_PARSE_ERROR }

    /**
     * Where a socket was in its life when it ended without giving the turn its terminal.
     *
     * The distinction is what makes an outage diagnosable from the persisted trace alone: an
     * [UPGRADE] failure names the path that reaches the server at all (a tunnel's connect leg),
     * a [BEFORE_FIRST_FRAME] failure names a connection that died waiting on the first frame,
     * and a [MID_FRAME] failure names the data path dropping an established stream.
     */
    enum class EndPhase { UPGRADE, BEFORE_FIRST_FRAME, MID_FRAME }

    /**
     * The bounded exception vocabulary the trace may carry. A raw class NAME is already text a
     * support bundle must be able to trust: obfuscated or third-party classes never appear here,
     * and anything outside the known set is recorded as UNKNOWN, not spelled out.
     */
    enum class ExceptionCategory {
        CONNECT_FAILED,
        IO,
        EOF,
        SSL,
        TIMEOUT,
        CANCELLED,
        UNKNOWN,
        ;

        companion object {
            /** Simple-name match against the bounded set; the JDK names we actually see. */
            fun of(exception: Throwable?): ExceptionCategory? {
                val simple = exception?.javaClass?.simpleName ?: return null
                return when (simple) {
                    // The class alone cannot prove WHERE a timeout happened, so a socket
                    // timeout is a generic TIMEOUT; ConnectException is Java's socket
                    // connection error, typically a refusal, so CONNECT_FAILED.
                    "ConnectException" -> CONNECT_FAILED

                    "SocketTimeoutException", "TimeoutException" -> TIMEOUT

                    "EOFException" -> EOF

                    "SSLException", "SSLHandshakeException" -> SSL

                    "IOException" -> IO

                    else -> UNKNOWN
                }
            }
        }
    }

    /**
     * Bounded, persistable detail about how a socket ended. Codes and categories only: no peer
     * text, no exception messages, no raw payload — a close reason or an I/O message can carry
     * both peer-supplied text and local paths.
     *
     * Two codes, because they come from different doors: [httpResponseCode] is the HTTP status
     * that refused or failed the upgrade; [wsCloseCode] is the peer's WebSocket close code from a
     * clean close. At most one is set.
     *
     * Two durations, each absent rather than zeroed when it has no meaning:
     * [openToLastFrameMs] exists only once a frame actually arrived; [openToEndMs] measures the
     * socket's whole life when it opened at all. A failure during the upgrade has neither.
     */
    data class SocketEndDetail(
        val phase: EndPhase,
        val httpResponseCode: Int?,
        val wsCloseCode: Int?,
        val exceptionCategory: ExceptionCategory?,
        val openToLastFrameMs: Long?,
        val openToEndMs: Long?,
    )

    /** Auth token was resolved (or failed) before socket connect. */
    fun onAuthResolved(requestId: String, outcome: AuthOutcome)

    /** WebSocket onOpen fired; auth frame send attempted. */
    fun onSocketOpened(requestId: String)

    /** Send entry: the call to WebSocket.send is about to be made. Encode has passed. */
    fun onSendAttempted(requestId: String)

    /** Auth frame send result. */
    fun onSendResult(requestId: String, outcome: SendOutcome)

    /** Server terminal received (Done or Error from server). Carries the bounded error code if any. */
    fun onTerminalReceived(requestId: String, origin: TerminalOrigin, errorCode: String?)

    /**
     * The socket ended without giving the turn its answer: WebSocket onFailure (connection lost or
     * upgrade refused), or a clean onClosed that arrives mid-turn with no terminal. May occur after
     * a partial response. A normal close is NOT exempt -- an ended stream is the same outage as a
     * failed one, so implementers must not assume this only fires on failure callbacks.
     *
     * [stillNeeded] says whether the failure was news about a turn that was still waiting for it.
     * A socket that dies after the turn's terminal arrived, or after the exchange was cancelled,
     * is being torn down because the turn no longer needs it: the close is the expected
     * consequence, not a connection failure, and a consumer that reports it as one tells the
     * reader a finished turn failed to connect.
     */
    fun onConnectionFailed(requestId: String, stillNeeded: Boolean)

    /**
     * The socket ended, with [detail] saying how. Callers that only care whether the turn lost its
     * socket can stay on [onConnectionFailed]; implementers that persist a trace should override
     * this one so the diagnosis does not need logcat.
     */
    fun onConnectionEnded(requestId: String, stillNeeded: Boolean, detail: SocketEndDetail) {
        onConnectionFailed(requestId, stillNeeded)
    }
}
