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

/**
 * The voice-control status line shown in settings, in the order the gate checks permission,
 * setup, conflicts, context and route. The first matching row wins
 * (`voice-control-core.md` > "Privacy and UX").
 *
 * `capturing` is whether the microphone is actually running, not whether the gate allows it: the
 * mode reads `WakeWord`/`Continuous` whenever the route is eligible, so an eligible route whose
 * capture never started must not read as "Active".
 */
internal fun voiceControlStatus(
    mode: ListeningMode,
    gate: VoiceControlGateState,
    micExposure: MicExposure,
    permissionGranted: Boolean,
    capturing: Boolean = true,
): String {
    if (!permissionGranted) return "Blocked: microphone permission required"
    if (gate.isNotAllowed(EnabledByUserCondition.ID)) return "Disabled in settings"
    gate.rules[ModelsReadyCondition.ID]?.let { modelsReadyStatus(it) }?.let { return it }
    if (!gate.setupPassed) return "Blocked: setup"
    if (gate.isNotAllowed(NotOnCallCondition.ID)) return "Blocked: phone call in progress"
    if (gate.isNotAllowed(NotCastingCondition.ID)) return "Blocked: casting active"
    if (gate.isNotAllowed(BatteryOkCondition.ID)) return "Blocked: battery saver"
    if (gate.isNotAllowed(OtherAppPlayingCondition.ID)) return "Blocked: another app is playing audio"
    if (!gate.contextPassed) return "Inactive: no playback or foreground context"
    return when (micExposure) {
        MicExposure.NoMic -> "No microphone on this route"

        MicExposure.Exposed -> "Built-in microphone; a headset or earbud microphone is required"

        MicExposure.Isolated -> when {
            capturing && mode == ListeningMode.Continuous -> "Active (grace period)"
            capturing && mode == ListeningMode.WakeWord -> "Active (wake word required)"
            else -> "Off"
        }
    }
}

/**
 * The `models_ready` row says why the models are not ready: a failed download reads as failed, a
 * download that is running reads as in progress, and models that are not downloading at all (a
 * language with no voice support, or a download waiting for free space) read as not downloaded.
 */
private fun modelsReadyStatus(state: VoiceControlRuleState): String? = when (state) {
    VoiceControlRuleState.Allowed -> null

    is VoiceControlRuleState.Blocked -> "Blocked: model download failed"

    is VoiceControlRuleState.Unknown -> when (state.reason) {
        ModelsReadyCondition.REASON_NOT_DOWNLOADED -> "Blocked: models not downloaded"
        else -> "Blocked: model download in progress"
    }
}

/**
 * A rule that is `Unknown` or `Blocked` is not `Allowed`, and the gate treats either as a
 * non-passing condition, so the status must too. A rule absent from the map is not evidence of
 * a blocker (the gate's rule set can be partial), so it is ignored rather than guessed at.
 */
private fun VoiceControlGateState.isNotAllowed(ruleId: String): Boolean = rules[ruleId]?.let { it !is VoiceControlRuleState.Allowed } ?: false
