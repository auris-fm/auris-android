package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.UserSetting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/**
 * Drives the guided first try's sheet over the player (spec onboarding.md,
 * guided first try): the three lines show at once and are done in order, each
 * ticked only when its recognized command ran and the player confirmed it.
 * The sheet can be dismissed at any point and is offered once — the offer is
 * spent on finishing and on dismissal alike.
 */
class GuidedTryViewModel(
    guidedTryObserver: GuidedTryObserver,
    settings: Settings,
    private val settingsFlag: UserSetting<Boolean> = settings.onboardingGuidedTryOffered,
    scope: CoroutineScope,
) {

    private val _state = MutableStateFlow(GuidedTryStateMachine.initial())

    /** The sheet's state, as the state machine reduces it. */
    val state: StateFlow<GuidedTryStateMachine.State> = _state.asStateFlow()

    init {
        guidedTryObserver.events
            .onEach { handle(GuidedTryStateMachine.Event.Confirmed(it)) }
            .launchIn(scope)
    }

    private fun handle(event: GuidedTryStateMachine.Event) {
        _state.value = GuidedTryStateMachine.reduce(_state.value, event)
        if (_state.value.phase != GuidedTryStateMachine.Phase.Showing) {
            // The offer is spent on finishing and on dismissal alike (it is
            // offered once).
            settingsFlag.set(true, updateModifiedAt = false)
        }
    }

    fun dismiss() = handle(GuidedTryStateMachine.Event.Dismissed)
}
