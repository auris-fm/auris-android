package au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions

import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlRule
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlRuleGroup
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlRuleState
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class ModelsReadyCondition(
    private val isReady: Boolean = true,
    private val failed: Boolean = false,
) : VoiceControlRule {

    override val id = ID
    override val group = VoiceControlRuleGroup.Setup

    private val mutableState = MutableStateFlow(evaluate())
    override val state: StateFlow<VoiceControlRuleState> = mutableState

    fun update(isReady: Boolean, failed: Boolean = false) {
        mutableState.value = evaluate(isReady, failed)
    }

    /** Follow a download state: `Ready` allows listening, `Failed` blocks it, a download in
     *  progress is loading, and a download that is not running (not started, or waiting for free
     *  space) is not downloaded — the settings status line tells each of them apart. */
    fun update(state: ModelDownloadState) {
        mutableState.value = when (state) {
            is ModelDownloadState.Ready -> VoiceControlRuleState.Allowed

            is ModelDownloadState.Failed -> VoiceControlRuleState.Blocked(REASON_DOWNLOAD_FAILED)

            is ModelDownloadState.Downloading -> VoiceControlRuleState.Unknown(REASON_LOADING)

            is ModelDownloadState.NotStarted, is ModelDownloadState.NeedsFreeSpace ->
                VoiceControlRuleState.Unknown(REASON_NOT_DOWNLOADED)
        }
    }

    fun evaluate(): VoiceControlRuleState = evaluate(isReady, failed)

    internal fun evaluate(isReady: Boolean, failed: Boolean): VoiceControlRuleState {
        return when {
            isReady -> VoiceControlRuleState.Allowed
            failed -> VoiceControlRuleState.Blocked(REASON_DOWNLOAD_FAILED)
            else -> VoiceControlRuleState.Unknown(REASON_LOADING)
        }
    }

    companion object {
        const val ID = "models_ready"

        /** Why `models_ready` is not allowed, so the status line can say which. */
        const val REASON_LOADING = "models_loading"
        const val REASON_DOWNLOAD_FAILED = "model_download_failed"
        const val REASON_NOT_DOWNLOADED = "models_not_downloaded"

        /**
         * A condition fed by the download controller's state (voice-control-core.md: the gate
         * admits listening when the models are installed). The first value is read from the flow
         * synchronously, so a gate read at process start never starts from the permissive
         * [ModelsReadyCondition] default; every later emission updates the rule in [scope].
         */
        fun following(
            state: StateFlow<ModelDownloadState>,
            scope: CoroutineScope,
        ): ModelsReadyCondition {
            val condition = ModelsReadyCondition(isReady = false)
            condition.update(state.value)
            scope.launch {
                state.collect { condition.update(it) }
            }
            return condition
        }
    }
}
