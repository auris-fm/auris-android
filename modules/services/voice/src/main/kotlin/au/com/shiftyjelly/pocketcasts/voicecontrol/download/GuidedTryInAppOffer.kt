package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import android.content.Context
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Singleton

/**
 * The in-app offer of the guided first try (review round: the "later in the
 * app" cases — the models finishing while the app is open, a background finish
 * without notification permission, and the next open — had no offer at all).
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
    /** True when the guided try should be shown in place right now; the call
     *  spends the offer when it returns true. */
    fun shouldOfferNow(): Boolean {
        val decision = GuidedTryOffer.decide(
            modelsReady = modelDownloadController.state.value is au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState.Ready &&
                voiceLanguageSupport.isSupported(),
            introFinished = settings.hasCompletedOnboarding(),
            micGranted = context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED,
            offeredBefore = settings.onboardingGuidedTryOffered.value,
        )
        if (decision == GuidedTryOffer.Decision.Offer) {
            settings.onboardingGuidedTryOffered.set(true, updateModifiedAt = false)
            return true
        }
        return false
    }

    /** Re-evaluates [shouldOfferNow] whenever the download state moves (the
     *  models finishing while the app is open) and once per collection (the
     *  app opening or coming to the foreground) — the current state's value is
     *  re-emitted on every start. */
    fun shouldOfferNowFlow(): Flow<Boolean> =
        modelDownloadController.state.map { shouldOfferNow() }.distinctUntilChanged()
}
