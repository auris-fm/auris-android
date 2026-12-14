package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState

/**
 * Maps the download state to a listening decision. The service consults this instead of
 * downloading: the download lives in [ModelDownloadService]; voice stays blocked until
 * the models are verified (Onboarding: "voice stays blocked until it is installed").
 */
object ModelReadinessGate {

    fun decide(state: ModelDownloadState): Decision = when (state) {
        is ModelDownloadState.Ready -> Decision.Admit
        is ModelDownloadState.Downloading -> Decision.Block(
            "models are downloading (${state.progressPercent}%)",
        )
        is ModelDownloadState.NeedsFreeSpace -> Decision.Block(
            "Needs ${state.requiredBytes} B free space",
        )
        is ModelDownloadState.Failed -> Decision.Block(
            "Model download failed: ${state.reason}",
        )
        ModelDownloadState.NotStarted -> Decision.Block("no model download has started")
    }

    sealed interface Decision {
        data object Admit : Decision
        data class Block(val reason: String) : Decision
    }
}
