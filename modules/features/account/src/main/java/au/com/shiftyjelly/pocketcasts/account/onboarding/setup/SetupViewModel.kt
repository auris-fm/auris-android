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
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupCaptureStatus
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupDownloadStatus
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupMicLevel
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupStep
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupWakeWordSignal
import au.com.shiftyjelly.pocketcasts.preferences.voice.VoiceLanguageChooser
import au.com.shiftyjelly.pocketcasts.preferences.voice.VoiceLanguages
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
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
    private val wakeWordSignal: SetupWakeWordSignal,
    private val setupDownloadStatus: SetupDownloadStatus,
    private val setupCaptureStatus: SetupCaptureStatus,
    micLevelSource: SetupMicLevel,
) : ViewModel() {

    private val flow = SetupFlowModel(settings)

    private val offer = SetupVoiceOfferModel(
        voiceSupported = VoiceLanguages.supported(context.resources.configuration.locales[0].language),
        chosenLanguage = settings.voiceLanguageOverride.value,
    )

    private val wakeWord = SetupWakeWordModel()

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

    /** Whether the wake word was heard on step 3 ("I heard you."). */
    var didHearYou: Boolean by mutableStateOf(false)
        private set

    /** The nudge shown while step 3 is still listening. */
    var retryHintShown: Boolean by mutableStateOf(false)
        private set

    /** The wave step 3 shows while it listens; gone once the name is heard. */
    var showsListeningWave: Boolean by mutableStateOf(true)
        private set

    // ---- step 3's download line: the models it needs for what comes after setup ----

    /** Whether the downloaded voice models are verified and ready. */
    var wakeWordDownloadReady: Boolean by mutableStateOf(false)
        private set

    /** The download's percent while it runs; null once ready. */
    var wakeWordDownloadPercent: Int? by mutableStateOf(null)
        private set

    /** Whether the microphone is capturing right now: step 3's miss clock only runs then. */
    private var captureRunning: Boolean = false

    /** The connected external microphone's name; null when none is connected. */
    val externalMicrophoneName: StateFlow<String?> = externalMicrophoneStatus.name

    /**
     * The microphone's live input level (0…1) while capture runs; step 3's wave breathes with it.
     * The capture pipeline computes the level and drops it — nothing recorded or sent.
     */
    val micLevel: StateFlow<Float> = micLevelSource.level

    init {
        // Presenting the flow records that setup began, so a kill on the opening or on step 1
        // resumes instead of skipping setup for good.
        SetupLaunch.onPresent(settings, firstRunRequested = !settings.hasCompletedOnboarding())

        // Step 2 needs an external microphone connected: a resume at step 2 with no headset in,
        // or a headset unplugged while step 2 is up, goes back to step 1's waiting state.
        viewModelScope.launch {
            externalMicrophoneStatus.name.collect { name ->
                flow.ensureExternalMicrophone(hasExternalMicrophone = name != null)
                onStepChanged()
            }
        }

        // The wake-word stage reports a detection only while step 3 is up: the signal confirms
        // "I heard you" and the step stays for its own "Continue".
        viewModelScope.launch {
            wakeWordSignal.heard.collect {
                if (flow.step != SetupStep.WakeWord) return@collect
                wakeWord.heardWakeWord(flow)
                didHearYou = wakeWord.didHearYou
                showsListeningWave = wakeWord.showsListeningWave
                onStepChanged()
            }
        }

        // A miss on step 3 is 8 seconds of ACTIVE listening: the miss clock is ticked only while
        // the voice service is actually capturing (the gate blocked or the microphone was lost
        // does not count), so the screen watches capture and ticks the clock.
        viewModelScope.launch {
            setupCaptureStatus.capturing.collect { running -> captureRunning = running }
        }
        viewModelScope.launch {
            while (isActive) {
                delay(WAKE_WORD_TICK_MS)
                if (flow.step == SetupStep.WakeWord && captureRunning) {
                    wakeWord.tick(SetupWakeWordModel.TICK_SECONDS)
                    retryHintShown = wakeWord.retryHintShown
                }
            }
        }

        // The download's progress feeds step 3's line while the step is up.
        viewModelScope.launch {
            setupDownloadStatus.progress.collect { progress ->
                wakeWordDownloadReady = progress.ready
                wakeWordDownloadPercent = progress.percent.takeUnless { progress.ready }
            }
        }
    }

    /** The flow moved. */
    private fun onStepChanged() {
        step = flow.step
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
        onStepChanged()
    }

    fun listenWithoutVoice() {
        SetupHeadsetModel(hasExternalMicrophone = false).listenWithoutVoice(flow, settings)
        onStepChanged()
    }

    /**
     * True when this tap should show the system microphone prompt (only on tap, only once). With
     * the microphone already granted the tap continues without a prompt and returns false.
     */
    fun microphoneAllowTapped(): Boolean {
        val prompt = microphone.tappedAllow(flow, settings)
        onStepChanged()
        return prompt
    }

    fun microphoneResolved(granted: Boolean) {
        microphone.resolve(granted, flow, settings)
        onStepChanged()
    }

    /** Step 3's "Continue" after "I heard you": the account step. */
    fun continueFromWakeWord() {
        if (!didHearYou) return
        flow.advance()
        onStepChanged()
    }

    companion object {
        /** How often step 3's miss clock is ticked while its screen is up. */
        const val WAKE_WORD_TICK_MS: Long = 250
    }
}
