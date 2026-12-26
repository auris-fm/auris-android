package au.com.shiftyjelly.pocketcasts.voicecontrol.tts

import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlRuleState
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.ModelsReadyCondition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

class TtsPreWarmer(
    private val ttsEngine: TtsEngine,
    private val modelsReady: ModelsReadyCondition,
    private val scope: CoroutineScope,
    /** English: the spoken-line resolver's own fallback language, so the warmed voice is the
     *  one the first spoken line asks for. Never the device UI locale. */
    private val defaultLanguage: String = "en",
) {
    fun onModelsStateChanged() {
        if (modelsReady.state.value is VoiceControlRuleState.Allowed) {
            scope.launch {
                ttsEngine.warmUp(defaultLanguage)
            }
        }
    }
}
