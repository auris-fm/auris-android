package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.UserSetting
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRoute
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRouteMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/**
 * Drives the guided first try's screen (spec onboarding.md): it shows the
 * phrase, waits until earbuds or a headset are connected, listens, and
 * confirms when the phrase's pause actually runs. It can be dismissed and is
 * offered once — the offer is spent on dismiss and on confirmation alike.
 */
class GuidedTryViewModel(
    routeMonitor: AudioRouteMonitor,
    guidedTryObserver: GuidedTryObserver,
    settings: Settings,
    private val settingsFlag: UserSetting<Boolean> = settings.onboardingGuidedTryOffered,
    scope: CoroutineScope,
) {

    private val _state = MutableStateFlow(GuidedTryStateMachine.initial())

    /** The screen's phase, as the state machine reduces it. */
    val state: StateFlow<GuidedTryStateMachine.State> = _state.asStateFlow()

    private val currentPhase: GuidedTryStateMachine.Phase get() = _state.value.phase

    init {
        routeMonitor.route
            .onEach { route ->
                if (route is AudioRoute.Headset && route.hasMicrophone) {
                    handle(GuidedTryStateMachine.Event.HeadsetConnected)
                }
            }
            .launchIn(scope)
        guidedTryObserver.events
            .onEach { handle(GuidedTryStateMachine.Event.CommandMatched) }
            .launchIn(scope)
    }

    private fun handle(event: GuidedTryStateMachine.Event) {
        _state.value = GuidedTryStateMachine.reduce(_state.value, event)
        val phase = currentPhase
        if (phase == GuidedTryStateMachine.Phase.Confirmed ||
            phase == GuidedTryStateMachine.Phase.Dismissed
        ) {
            // The offer is spent on confirmation and dismissal alike (it is
            // offered once).
            settingsFlag.set(true, updateModifiedAt = false)
        }
    }

    fun dismiss() = handle(GuidedTryStateMachine.Event.Dismissed)
}
