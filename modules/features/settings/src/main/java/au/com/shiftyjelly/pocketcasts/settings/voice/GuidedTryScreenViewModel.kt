package au.com.shiftyjelly.pocketcasts.settings.voice

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.voicecontrol.download.GuidedTryObserver
import au.com.shiftyjelly.pocketcasts.voicecontrol.download.GuidedTryStateMachine
import au.com.shiftyjelly.pocketcasts.voicecontrol.download.GuidedTryViewModel
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRouteMonitor
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * Hilt wrapper around the guided first try's [GuidedTryViewModel] for the
 * Settings-hosted screen. Also reports whether the models are verified-ready,
 * which decides whether the try is offered at all (spec onboarding.md).
 */
@HiltViewModel
class GuidedTryScreenViewModel @Inject constructor(
    routeMonitor: AudioRouteMonitor,
    guidedTryObserver: GuidedTryObserver,
    settings: Settings,
    modelDownloadController: au.com.shiftyjelly.pocketcasts.voicecontrol.download.ModelDownloadController,
) : ViewModel() {
    private val settings: Settings = settings

    /** Whether the download is verified-ready: the try is offered only then. */
    // Byte-weighted controller state (the notification's numbers): the
    // percentage only ever rises, unlike the per-file manager state.
    val modelsReady: StateFlow<Boolean> = modelDownloadController.state
        .map { it is ModelDownloadState.Ready }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Whether the one-time offer was already spent. */
    val offeredBefore: Boolean get() = settings.onboardingGuidedTryOffered.value

    private val core = GuidedTryViewModel(
        routeMonitor = routeMonitor,
        guidedTryObserver = guidedTryObserver,
        settings = settings,
        scope = viewModelScope,
    )

    /** The screen's phase (waiting for headset, listening, confirmed, dismissed). */
    val phase: StateFlow<GuidedTryStateMachine.Phase> = core.state
        .map { it.phase }
        .stateIn(viewModelScope, SharingStarted.Eagerly, GuidedTryStateMachine.Phase.WaitingForHeadset)

    fun dismiss() = core.dismiss()
}
