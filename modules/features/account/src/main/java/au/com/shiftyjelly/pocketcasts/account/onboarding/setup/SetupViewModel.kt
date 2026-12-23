package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.voice.ExternalMicrophoneStatus
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupDownloadStatus
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupPracticeCommand
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupPracticeHandoff
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupStep
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupWakeWordSignal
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
    private val wakeWordSignal: SetupWakeWordSignal,
    private val setupDownloadStatus: SetupDownloadStatus,
    private val practiceHandoff: SetupPracticeHandoff,
    private val practicePlayerFactory: SetupPracticePlayerFactory,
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

    // ---- step 4 (practice): the commands, the clip's player and the download it needs ----

    var practiceCommand: SetupPracticeCommand? by mutableStateOf(null)
        private set

    var practiceDownloadPercent: Int? by mutableStateOf(null)
        private set

    var practiceDownloadReady: Boolean by mutableStateOf(false)
        private set

    var practicePlaying: Boolean by mutableStateOf(false)
        private set

    var practicePositionSeconds: Double by mutableDoubleStateOf(0.0)
        private set

    private var practiceSession: SetupPracticeSession? = null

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
                onStepChanged()
            }
        }

        // The wake-word stage reports a detection only while step 3 is up: the signal moves the
        // flow on to the practice step.
        viewModelScope.launch {
            wakeWordSignal.heard.collect {
                if (flow.step != SetupStep.WakeWord) return@collect
                wakeWord.heardWakeWord(flow)
                didHearYou = wakeWord.didHearYou
                onStepChanged()
            }
        }

        // The practice needs the models: while the step is up the download's percent and its
        // finish move the step; before the step it is remembered for when the step arrives.
        viewModelScope.launch {
            setupDownloadStatus.progress.collect { progress ->
                val session = practiceSession
                if (session != null) {
                    if (progress.ready) session.downloadBecameReady() else session.updateDownload(progress.percent)
                    refreshPracticeState()
                } else {
                    practiceDownloadReady = progress.ready
                    practiceDownloadPercent = progress.percent.takeUnless { progress.ready }
                }
            }
        }

        // A resume straight onto step 4 needs its session from the start.
        syncPractice()
    }

    /** The flow moved: the practice session follows the step it belongs to. */
    private fun onStepChanged() {
        step = flow.step
        syncPractice()
    }

    private fun syncPractice() {
        if (flow.step == SetupStep.Commands) {
            if (practiceSession == null) {
                val model = SetupPracticeModel(downloadReady = practiceDownloadReady)
                if (!practiceDownloadReady) {
                    practiceDownloadPercent?.let { model.updateDownload(it) }
                }
                val session = SetupPracticeSession(
                    player = practicePlayerFactory.create(),
                    handoff = practiceHandoff,
                    model = model,
                    onChanged = { refreshPracticeState() },
                )
                practiceSession = session
                session.start(viewModelScope)
                refreshPracticeState()
            }
        } else {
            practiceSession?.let {
                it.stop()
                practiceSession = null
            }
        }
    }

    private fun refreshPracticeState() {
        val session = practiceSession ?: return
        practiceCommand = session.model.currentCommand
        practiceDownloadReady = session.model.downloadReady
        practiceDownloadPercent = session.model.downloadPercent
        practicePlaying = session.isPlaying
        practicePositionSeconds = session.positionSeconds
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

    /** A miss on step 3: setup keeps listening and shows the hint. */
    fun wakeWordMissed() {
        wakeWord.showRetryHint()
        retryHintShown = wakeWord.retryHintShown
    }

    /** "Practice later" on step 4: the account step, practice left to the guided first try. */
    fun practiceLater() {
        val session = practiceSession ?: return
        session.model.practiceLater(flow)
        onStepChanged()
    }

    /** All three commands confirmed: practice is done, so the guided first try need not repeat it. */
    fun finishPractice() {
        val session = practiceSession ?: return
        session.model.finish(flow, settings)
        onStepChanged()
    }
}
