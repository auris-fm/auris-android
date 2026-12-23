package au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions

import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupListening
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlRule
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlRuleGroup
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlRuleState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * `SetupAllowsListening` (voice-control-core.md): first-run setup is finished, or the user is on
 * an onboarding practice step (3 or 4). Steps 1, 2 and 5 never listen. Re-read whenever the setup
 * flow moves — a step change, or setup finishing.
 *
 * "Finished" is the same rule the app's setup launch decision (`SetupLaunch.shouldOpen`) answers
 * with: setup is never presented to a signed-in user, so a stored step left behind by such a user
 * reads as finished, not as a permanent block on listening.
 */
class SetupAllowsListeningCondition(
    private val settings: Settings,
    /** Whether the user is signed in: setup is never presented to a signed-in user. */
    private val isLoggedIn: () -> Boolean = { false },
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
) : VoiceControlRule {

    override val id = ID

    private fun initialListening(): SetupListening = SetupListening.of(
        stepName = settings.onboardingSetupStep.flow.value,
        done = settings.onboardingSetupDone.flow.value,
        firstRunRequested = !settings.hasCompletedOnboarding(),
        isLoggedIn = isLoggedIn(),
    )
    override val group = VoiceControlRuleGroup.Setup

    /** What setup allows right now; the step-3 exception on `ModelsReady` reads it too. */
    val listening: StateFlow<SetupListening> = combine(
        settings.onboardingSetupStep.flow,
        settings.onboardingSetupDone.flow,
    ) { stepName: String, done: Boolean ->
        SetupListening.of(
            stepName = stepName,
            done = done,
            firstRunRequested = !settings.hasCompletedOnboarding(),
            isLoggedIn = isLoggedIn(),
        )
    }.stateIn(scope, SharingStarted.Eagerly, initialListening())

    override val state: StateFlow<VoiceControlRuleState> = listening
        .map { evaluate(it) }
        .stateIn(scope, SharingStarted.Eagerly, evaluate())

    fun evaluate(): VoiceControlRuleState = evaluate(initialListening())

    internal fun evaluate(listening: SetupListening): VoiceControlRuleState = if (listening.allowsListening) {
        VoiceControlRuleState.Allowed
    } else {
        VoiceControlRuleState.Blocked("setup_not_finished")
    }

    companion object {
        const val ID = "setup_allows_listening"
    }
}
