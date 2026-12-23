package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.voice.ExternalMicrophoneStatus
import au.com.shiftyjelly.pocketcasts.preferences.voice.VoiceLanguageChooser
import au.com.shiftyjelly.pocketcasts.preferences.voice.VoiceLanguages
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Holds the setup flow's screen state: the opening, which step is showing, and the choices the
 * step screens make. The decisions themselves live in the step models; this only keeps their
 * results observable to Compose.
 */
@HiltViewModel
class SetupViewModel @Inject constructor(
    @ApplicationContext context: Context,
    private val settings: Settings,
    private val externalMicrophoneStatus: ExternalMicrophoneStatus,
    private val voiceLanguageChooser: VoiceLanguageChooser,
) : ViewModel() {

    private val flow = SetupFlowModel(settings)

    private val offer = SetupVoiceOfferModel(
        voiceSupported = VoiceLanguages.supported(context.resources.configuration.locales[0].language),
        chosenLanguage = settings.voiceLanguageOverride.value,
    )

    private val microphone = SetupMicrophoneModel(
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            MicrophonePermission.Granted
        } else {
            MicrophonePermission.NotDetermined
        },
    )

    var step: SetupStep by mutableStateOf(flow.step)
        private set

    var showingOpening: Boolean by mutableStateOf(flow.shouldPlayOpening)
        private set

    var offerShows: Boolean by mutableStateOf(offer.showsOffer)
        private set

    /** The connected external microphone's name; null when none is connected. */
    val externalMicrophoneName: StateFlow<String?> = externalMicrophoneStatus.name

    init {
        // Presenting the flow records that setup began, so a kill on the opening or on step 1
        // resumes instead of skipping setup for good.
        SetupLaunch.onPresent(settings, firstRunRequested = !settings.hasCompletedOnboarding())

        // Step 2 needs an external microphone connected: a resume at step 2 with no headset in,
        // or a headset unplugged while step 2 is up, goes back to step 1's waiting state.
        viewModelScope.launch {
            externalMicrophoneStatus.name.collect { name ->
                flow.ensureExternalMicrophone(hasExternalMicrophone = name != null)
                step = flow.step
            }
        }
    }

    val offerLanguages: List<String> get() = offer.languages

    fun openingEnded() {
        flow.markOpeningPlayed()
        showingOpening = false
    }

    fun chooseLanguage(language: String) {
        if (!offer.choose(language)) return
        voiceLanguageChooser.choose(language)
        offerShows = false
    }

    fun continueFromHeadset() {
        flow.advance()
        step = flow.step
    }

    fun listenWithoutVoice() {
        SetupHeadsetModel(hasExternalMicrophone = false).listenWithoutVoice(flow, settings)
        step = flow.step
    }

    /**
     * True when this tap should show the system microphone prompt (only on tap, only once). With
     * the microphone already granted the tap continues without a prompt and returns false.
     */
    fun microphoneAllowTapped(): Boolean {
        val prompt = microphone.tappedAllow(flow, settings)
        step = flow.step
        return prompt
    }

    fun microphoneResolved(granted: Boolean) {
        microphone.resolve(granted, flow, settings)
        step = flow.step
    }
}
