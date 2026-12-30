package au.com.shiftyjelly.pocketcasts.voicecontrol.playback

import au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudConversationMode
import au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteContext
import au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteHint
import au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteTurn
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.PlaybackContext
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceResponse
import org.mockito.kotlin.mock

/** Fixture adapter: exercises invocation-local duck reporting through main's prepared dispatch API. */
abstract class ObservingCloudRouteTestAdapter : VoiceCloudRouteSink by mock<VoiceCloudRouteSink>() {
    abstract suspend fun reportRoute(request: String, context: PlaybackContext): VoiceResponse

    override suspend fun prepareTurn(request: String, context: PlaybackContext, isLiveGraceTurn: Boolean, capturedOrigin: Long?, isWakeOriginated: Boolean, hint: CloudRouteHint?, logicalRequestId: String?, isRetry: Boolean, sourceLanguage: String?, snapshotCaptured: Boolean, speechStartedAtMs: Long?, captureId: java.util.UUID?): CloudRouteTurn = CloudRouteTurn(
        request = request,
        context = CloudRouteContext(),
        requestId = logicalRequestId ?: java.util.UUID.randomUUID().toString(),
        conversationId = java.util.UUID.randomUUID().toString(),
        conversationMode = CloudConversationMode.Create,
        capturedOrigin = capturedOrigin,
        sourceLanguage = sourceLanguage,
        speechStartedAtMs = speechStartedAtMs,
    )

    override suspend fun dispatchPrepared(prepared: CloudRouteTurn, isRetry: Boolean): CloudTurnResult = dispatchPreparedReporting(prepared, isRetry, null)

    /** The executor's auxiliary channel for the hold pause, captured at dispatch like production's. */
    var holdChannel: ((VoiceActionOutcome) -> Unit)? = null

    override suspend fun dispatchPreparedReporting(
        prepared: CloudRouteTurn,
        isRetry: Boolean,
        onHold: ((VoiceActionOutcome) -> Unit)?,
    ): CloudTurnResult {
        holdChannel = onHold
        return CloudTurnResult(
            feedback = reportRoute(prepared.request, PlaybackContext()),
            action = CloudRouteActionOutcome.Unknown,
        )
    }
}
