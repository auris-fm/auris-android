package au.com.shiftyjelly.pocketcasts.voicecontrol.setup

import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackend
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrCapabilities
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrResult
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.ModelSpec

/**
 * The ASR backend of onboarding step 3, where the models may not be downloaded yet.
 *
 * The step runs only the bundled wake-word stage, which needs no downloaded model: a detection is
 * reported to the screen and the turn ends there (voice-control-core.md: the step-3 `ModelsReady`
 * exception). This backend exists so the capture pipeline can start without the recognition
 * models — it is always ready, and [transcribe] is never reached because the engine drops every
 * utterance in the wake-word stage before recognition.
 */
class WakeWordStageOnlyBackend : AsrBackend {

    override suspend fun ensureReady(): Result<Unit> = Result.success(Unit)

    override suspend fun transcribe(samples: FloatArray, sampleRateHz: Int): AsrResult = error("wake-word stage only: recognition must not be reached")

    override val requiredModel: ModelSpec = ModelSpec(files = emptyList(), targetDir = "")

    override val capabilities: AsrCapabilities = AsrCapabilities(supportedLanguages = emptySet())

    override fun release() = Unit

    companion object {
        val instance: WakeWordStageOnlyBackend = WakeWordStageOnlyBackend()
    }
}
