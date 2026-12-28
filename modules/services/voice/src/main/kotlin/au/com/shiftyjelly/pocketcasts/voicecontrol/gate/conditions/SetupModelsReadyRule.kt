package au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions

import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlRule
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlRuleGroup
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlRuleState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/**
 * The gate's `models_ready` rule with onboarding's step-3 exception applied (voice-control-core.md):
 * on step 3 only the bundled wake-word stage runs, so the condition is `Allowed` without the
 * downloaded models. Everywhere else it is [ModelsReadyCondition]'s own report, unchanged — the raw
 * condition stays the readiness report its other readers consult.
 */
class SetupModelsReadyRule(
    private val modelsReady: ModelsReadyCondition,
    private val setupAllowsListening: SetupAllowsListeningCondition,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
) : VoiceControlRule {

    override val id = ModelsReadyCondition.ID
    override val group = VoiceControlRuleGroup.Setup

    override val state: StateFlow<VoiceControlRuleState> = combine(
        modelsReady.state,
        setupAllowsListening.listening,
    ) { models, listening ->
        evaluate(models, listening.allowsListeningBeforeModels)
    }.stateIn(scope, SharingStarted.Eagerly, evaluate())

    fun evaluate(): VoiceControlRuleState = evaluate(modelsReady.state.value, setupAllowsListening.listening.value.allowsListeningBeforeModels)

    internal fun evaluate(models: VoiceControlRuleState, beforeModelsAllowed: Boolean): VoiceControlRuleState = if (beforeModelsAllowed) VoiceControlRuleState.Allowed else models
}
