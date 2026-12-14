package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import kotlinx.coroutines.flow.StateFlow

/** Whether the phone's language has voice support (Onboarding: unsupported languages download nothing). */
interface VoiceLanguageSupport {
    fun isSupported(): Boolean
}

/** Disk verification for the controller's state: the same checks the listening service used to run. */
fun interface DiskVerifier {
    suspend operator fun invoke(): Boolean
}

/** Bytes still to be written (Onboarding: the free-space check covers the files still to write). */
fun interface MissingBytesFn {
    operator fun invoke(): Long
}

fun interface FreeSpaceFn {
    operator fun invoke(): Long
}

/** The downloader's per-file progress flow. */
fun interface ManagerStateFn {
    operator fun invoke(): StateFlow<ModelDownloadState>
}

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
