package au.com.shiftyjelly.pocketcasts.settings.voice

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.voicecontrol.download.GuidedTryObserver
import au.com.shiftyjelly.pocketcasts.voicecontrol.download.GuidedTryStateMachine
import au.com.shiftyjelly.pocketcasts.voicecontrol.download.GuidedTryViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn

/**
 * Hilt wrapper around the guided first try's [GuidedTryViewModel] for the
 * sheet the app shows over the player (spec onboarding.md, guided first try).
 */
@HiltViewModel
class GuidedTryScreenViewModel @Inject constructor(
    guidedTryObserver: GuidedTryObserver,
    settings: Settings,
) : ViewModel() {

    private val core = GuidedTryViewModel(
        guidedTryObserver = guidedTryObserver,
        settings = settings,
        scope = viewModelScope,
    )

    /** The sheet's state: the three lines, their ticks, the phase. */
    val state: StateFlow<GuidedTryStateMachine.State> = core.state
        .stateIn(viewModelScope, SharingStarted.Eagerly, GuidedTryStateMachine.initial())

    fun dismiss() = core.dismiss()
}
