package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import kotlinx.coroutines.flow.StateFlow

/** Whether the phone's language has voice support (Onboarding: unsupported languages download nothing). */
interface VoiceLanguageSupport {
    fun isSupported(): Boolean
}

/** Disk verification for the controller's state: ASR + router verified AND, when the
 *  language uses a platform translation model, that model downloaded too — the gate may not
 *  admit while voice should stay blocked: a "Ready" that ignores the translation
 *  model would let a listening start hit a missing model. */
class DiskVerifier(
    private val modelsVerified: suspend () -> Boolean,
    private val sourceLanguage: () -> String,
    private val translationAvailability: TranslationModelAvailability,
) {
    suspend operator fun invoke(): Boolean {
        if (!modelsVerified()) return false
        val language = sourceLanguage().lowercase()
        if (language in TranslationModelWarmup.warmLanguages) {
            translationAvailability.awaitInitialLoad()
            if (!translationAvailability.isReady(language)) return false
        }
        return true
    }
}

/** Bytes still to be written (Onboarding: the free-space check covers the files still to write). */
fun interface MissingBytesFn {
    operator fun invoke(): Long
}

fun interface FreeSpaceFn {
    operator fun invoke(): Long
}

/** Whether the platform's translation model is present (Onboarding: Ready must not be
 *  reported before it is, on the languages that use one). */
interface TranslationModelAvailability {
    /** The SAME answer recognition uses, so the gate and the engine can never disagree. */
    fun isReady(sourceLanguage: String): Boolean

    /** Suspends until the readiness cache has been loaded, so a gate read at process start does
     *  not mistake an installed model for a missing one. Never adds a second query. */
    suspend fun awaitInitialLoad()
}

/** The downloader's byte-weighted progress flow across the whole model set. */
fun interface ManagerStateFn {
    operator fun invoke(): StateFlow<ModelDownloadController.DownloadProgress?>
}

/**
 * Maps the download state to a listening decision. The service consults this instead of
 * downloading: the download lives in [ModelDownloadService]; voice stays blocked until
 * the models are verified (Onboarding: "voice stays blocked until it is installed").
 */
object ModelReadinessGate {

    /** The gate's real call site (VoiceControlService): the decision AWAITS the first disk
     *  check instead of reading `state.value` once — a listening start seconds after process
     *  start must wait for the ~470 MB hash, not stop on NotStarted. */
    suspend fun decideFor(controller: ModelDownloadController): Decision = decide(controller.awaitDiskState())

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
