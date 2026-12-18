package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import android.content.Context
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * The in-app offer of the guided first try.
 * Whenever the app is open or comes to the foreground, it asks here; an answer
 * of Offer spends the one offer, so a re-emitted Ready cannot re-offer.
 */
@Singleton
class GuidedTryInAppOffer @Inject constructor(
    private val modelDownloadController: ModelDownloadController,
    private val voiceLanguageSupport: VoiceLanguageSupport,
    private val settings: Settings,
    @ApplicationContext private val context: Context,
) {
    /** The completed-onboarding flag as a flow, seeded from settings: the flow
     *  must re-evaluate when onboarding COMPLETES (step 7: MainActivity sets
     *  the flag after the collector already started with Ready and a false
     *  flag — the download state never re-emits on its own, onboarding ends without a fresh emission). */
    private val _onboardingCompleted = MutableStateFlow(settings.hasCompletedOnboarding())

    /** Call when onboarding finishes (MainActivity, after setHasDoneInitialOnboarding). */
    fun markOnboardingCompleted() {
        _onboardingCompleted.value = true
    }

    /** Whether the guided try should be shown in place right now — side-effect
     *  free: the offer is NOT spent here. Spend it with [spend] at the moment
     *  the try is actually launched, so a collector that is alive but cannot
     *  show (the activity stopping, not RESUMED) never spends the one offer. */
    fun decide(): Boolean = GuidedTryOffer.decide(
        modelsReady = modelDownloadController.state.value is au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState.Ready &&
            voiceLanguageSupport.isSupported(),
        introFinished = _onboardingCompleted.value,
        micGranted = context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED,
        offeredBefore = settings.onboardingGuidedTryOffered.value,
    ) == GuidedTryOffer.Decision.Offer

    /** Spends the one offer. Returns false when it was already spent. */
    fun spend(): Boolean {
        if (settings.onboardingGuidedTryOffered.value) return false
        settings.onboardingGuidedTryOffered.set(true, updateModifiedAt = false)
        return true
    }

    /** Re-evaluates [decide] whenever the download state moves (the models
     *  finishing while the app is open), whenever onboarding completes, and
     *  once per collection (the app opening or coming to the foreground).
     *  Reports readiness only; the caller spends at launch. */
    fun offerReadyFlow(): Flow<Boolean> =
        combine(modelDownloadController.state, _onboardingCompleted) { _, _ -> decide() }
            // The flag can be set outside this class (any onboarding ending);
            // each new collection re-seeds from settings so the offer never
            // waits on a process restart.
            .onStart { _onboardingCompleted.value = settings.hasCompletedOnboarding() }
            .distinctUntilChanged()
}
