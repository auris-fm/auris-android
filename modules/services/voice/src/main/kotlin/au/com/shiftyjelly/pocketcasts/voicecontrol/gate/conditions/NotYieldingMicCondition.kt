package au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions

import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlRule
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlRuleGroup
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlRuleState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Help & feedback needs the microphone itself (the keyboard's voice input): while the page is
 * open the voice gate blocks, releasing the mic by the same path a call or another app's audio
 * uses, and un-blocking on leaving the page reacquires it.
 */
class NotYieldingMicCondition(
    private val request: MicYieldRequest,
    private val scope: CoroutineScope,
) : VoiceControlRule {

    override val id = ID
    override val group = VoiceControlRuleGroup.Conflicts

    private val mutableState = MutableStateFlow(evaluate())
    override val state: StateFlow<VoiceControlRuleState> = mutableState

    init {
        scope.launch {
            request.open.collect { mutableState.value = evaluate(it) }
        }
    }

    private fun evaluate(open: Boolean = request.open.value): VoiceControlRuleState = if (open) VoiceControlRuleState.Blocked(REASON) else VoiceControlRuleState.Allowed

    companion object {
        const val ID = "mic_yield"
        const val REASON = "NotYieldingMic"
    }
}
