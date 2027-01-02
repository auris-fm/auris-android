package au.com.shiftyjelly.pocketcasts.repositories.cloud

/**
 * A frame the client sends on the turn connection: the authentication frame, and the mid-turn
 * `interrupt` frame the interruption contract sends while the socket is still open. The server
 * answers with [CloudRouteEvent]s.
 */
sealed interface CloudTurnFrame {

    /**
     * One answer the user interrupted after its turn socket had already closed.
     *
     * It cannot be reported on its own socket any more, so it rides the NEXT turn's
     * [Authenticate] frame in the same conversation. Dropped when the conversation is abandoned.
     */
    data class InterruptReport(
        /** The wire identity of the interrupted turn. */
        val requestId: String,
        /** How far into the answer playback the user's speech landed. Omitted when unknown. */
        val playbackPositionMs: Long? = null,
    )

    /**
     * Sent mid-turn when the user's genuine speech stops the answer while the turn socket is
     * still open (cloud-assistant.md > Interruption, path 1). When the socket is already closed,
     * no such frame exists — the fact travels as an [InterruptReport] on the next auth frame.
     */
    data class Interrupt(
        val requestId: String,
        /** How far into the answer playback the user's speech landed. Omitted when unknown. */
        val playbackPositionMs: Long? = null,
    ) : CloudTurnFrame

    /**
     * The first frame on a turn, carrying the whole request. The access token travels here rather
     * than in a header, because the request is part of the socket's first message.
     */
    data class Authenticate(
        val accessToken: String,
        val requestId: String,
        val request: String,
        val context: CloudRouteContext,
        val capabilities: List<String>,
        val codecs: List<String>,
        /**
         * A read-only tool hint from a typed UI flow, when one supplied it. Optional and omitted
         * when absent.
         */
        val routeHint: CloudRouteHint? = null,
        /** The conversation this turn creates or resumes. */
        val conversationId: String,
        val conversationMode: CloudConversationMode,
        /** Optional ASR source-language tag, omitted when unknown. */
        val sourceLanguage: String? = null,
        /** Optional primary subtag of the app's UI language, omitted when unknown. */
        val uiLanguage: String? = null,
        /**
         * The answer the user interrupted after its socket had closed, reported with this turn.
         * One report per frame — the server accepts one object (and the most recent
         * interruption is the one that matters for the transcript). Null for the ordinary
         * turn; omitted on the wire, keeping the frame byte-identical to the frame that
         * existed before the field.
         */
        val interrupts: InterruptReport? = null,
        /**
         * The app-owned confirmation this turn answers, while one is pending
         * (`pending_confirmation`, cloud-assistant.md > Turn control fields). Null for an ordinary
         * turn, and omitted on the wire then.
         */
        val pendingConfirmation: CloudPendingConfirmation? = null,
    ) : CloudTurnFrame
}
