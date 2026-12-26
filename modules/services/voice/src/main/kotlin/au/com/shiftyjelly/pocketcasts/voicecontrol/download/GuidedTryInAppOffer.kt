package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import android.content.Context
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.voice.ExternalMicrophoneStatus
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * The in-app offer of the guided first try, evaluated AT PLAYBACK START (spec
 * onboarding.md, guided first try): the sheet is offered over the player only,
 * with at least a minute remaining, when voice can work — models (plus
 * translation where the language needs it) ready, microphone granted, an
 * external microphone connected. A start that cannot show the sheet spends
 * nothing: the offer waits for the next qualifying start. It is offered once;
 * spent with [spend] at the moment the try is actually launched.
 */
@Singleton
class GuidedTryInAppOffer @Inject constructor(
    private val modelDownloadController: ModelDownloadController,
    private val voiceLanguageSupport: VoiceLanguageSupport,
    private val externalMicrophoneStatus: ExternalMicrophoneStatus,
    private val settings: Settings,
    @ApplicationContext private val context: Context,
) {
    /** The completed-onboarding flag as a flow, seeded from settings: the flow
     *  must re-evaluate when onboarding COMPLETES (step 7: MainActivity sets
     *  the flag after the collector already started with Ready and a false
     *  flag — the download state never re-emits on its own, onboarding ends
     *  without a fresh emission). */
    private val _onboardingCompleted = MutableStateFlow(settings.hasCompletedOnboarding())

    /** Call when onboarding finishes (MainActivity, after setHasDoneInitialOnboarding). */
    fun markOnboardingCompleted() {
        _onboardingCompleted.value = true
    }

    /** Ask at a playback start: should the guided try's sheet be shown now,
     *  over the player, with this much of the episode left? Side-effect free:
     *  the offer is NOT spent here — spend it with [spend] at the moment the
     *  try is actually launched, so a start that cannot show the sheet (the
     *  player not on screen, too little remaining) never spends the one offer
     *  and the sheet waits for the next qualifying start. */
    fun decideAtPlaybackStart(playerOnScreen: Boolean, minuteRemaining: Boolean): Boolean = GuidedTryOffer.decide(
        modelsReady = modelDownloadController.state.value is au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState.Ready &&
            voiceLanguageSupport.isSupported(),
        introFinished = _onboardingCompleted.value,
        micGranted = context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED,
        externalMicConnected = externalMicrophoneStatus.name.value != null,
        playerOnScreen = playerOnScreen,
        minuteRemaining = minuteRemaining,
        offeredBefore = settings.onboardingGuidedTryOffered.value,
    ) == GuidedTryOffer.Decision.Offer

    /** Spends the one offer. Returns false when it was already spent. */
    fun spend(): Boolean {
        if (settings.onboardingGuidedTryOffered.value) return false
        settings.onboardingGuidedTryOffered.set(true, updateModifiedAt = false)
        return true
    }
}
