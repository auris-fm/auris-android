package au.com.shiftyjelly.pocketcasts.settings.voice

import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.EnabledByUserCondition
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlGateState
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlRuleState
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.BatteryOkCondition
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.ModelsReadyCondition
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotCastingCondition
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotOnCallCondition
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.OtherAppPlayingCondition
import au.com.shiftyjelly.pocketcasts.voicecontrol.mode.ListeningMode
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.MicExposure
import au.com.shiftyjelly.pocketcasts.localization.R as LR

/**
 * The voice-control status line shown in settings, in the order the gate checks permission,
 * setup, conflicts, context and route. The first matching row wins
 * (`voice-control-core.md` > "Privacy and UX").
 *
 * `capturing` is whether the microphone is actually running, not whether the gate allows it: the
 * mode reads `WakeWord`/`Continuous` whenever the route is eligible, so an eligible route whose
 * capture never started must not read as "Active".
 *
 * The status is a string resource id, resolved at the call site (the rule order is what this
 * function owns; the wording belongs to the localization module).
 */
internal fun voiceControlStatus(
    mode: ListeningMode,
    gate: VoiceControlGateState,
    micExposure: MicExposure,
    permissionGranted: Boolean,
    capturing: Boolean = true,
): Int {
    if (!permissionGranted) return LR.string.voice_control_status_blocked_mic_permission
    if (gate.isNotAllowed(EnabledByUserCondition.ID)) return LR.string.voice_control_status_disabled_in_settings
    gate.rules[ModelsReadyCondition.ID]?.let { modelsReadyStatus(it) }?.let { return it }
    if (!gate.setupPassed) return LR.string.voice_control_status_blocked_setup
    if (gate.isNotAllowed(NotOnCallCondition.ID)) return LR.string.voice_control_status_blocked_phone_call
    if (gate.isNotAllowed(NotCastingCondition.ID)) return LR.string.voice_control_status_blocked_casting
    if (gate.isNotAllowed(BatteryOkCondition.ID)) return LR.string.voice_control_status_blocked_battery_saver
    if (gate.isNotAllowed(OtherAppPlayingCondition.ID)) return LR.string.voice_control_status_blocked_other_app_audio
    if (!gate.contextPassed) return LR.string.voice_control_status_inactive_no_context
    return when (micExposure) {
        MicExposure.NoMic -> LR.string.voice_control_status_no_microphone

        MicExposure.Exposed -> LR.string.voice_control_status_exposed_microphone

        MicExposure.Isolated -> when {
            capturing && mode == ListeningMode.Continuous -> LR.string.voice_control_status_active_grace
            capturing && mode == ListeningMode.WakeWord -> LR.string.voice_control_status_active_wake_word
            else -> LR.string.voice_control_status_off
        }
    }
}

/**
 * The `models_ready` row says why the models are not ready: a failed download reads as failed, a
 * download that is running reads as in progress, and models that are not downloading at all (a
 * language with no voice support, or a download waiting for free space) read as not downloaded.
 */
private fun modelsReadyStatus(state: VoiceControlRuleState): Int? = when (state) {
    VoiceControlRuleState.Allowed -> null

    is VoiceControlRuleState.Blocked -> LR.string.voice_control_status_model_download_failed

    is VoiceControlRuleState.Unknown -> when (state.reason) {
        ModelsReadyCondition.REASON_NOT_DOWNLOADED -> LR.string.voice_control_status_models_not_downloaded
        else -> LR.string.voice_control_status_model_download_in_progress
    }
}

/**
 * A rule that is `Unknown` or `Blocked` is not `Allowed`, and the gate treats either as a
 * non-passing condition, so the status must too. A rule absent from the map is not evidence of
 * a blocker (the gate's rule set can be partial), so it is ignored rather than guessed at.
 */
private fun VoiceControlGateState.isNotAllowed(ruleId: String): Boolean = rules[ruleId]?.let { it !is VoiceControlRuleState.Allowed } ?: false
