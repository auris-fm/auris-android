package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import android.Manifest
import android.app.Application
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.voice.ExternalMicrophoneStatus
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupDownloadProgress
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupDownloadStatus
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupPracticeCommand
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupPracticeHandoff
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupStep
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupWakeWordSignal
import au.com.shiftyjelly.pocketcasts.preferences.voice.VoiceLanguageChooser
import au.com.shiftyjelly.pocketcasts.sharedtest.MainCoroutineRule
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Step 2 needs an external microphone connected and reads the real microphone permission: a
 * resume at step 2 with no headset in, or a headset unplugged while step 2 is up, goes back to
 * step 1's waiting state; a microphone already allowed from Settings continues without a prompt.
 */
@RunWith(RobolectricTestRunner::class)
@kotlin.OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SetupViewModelTest {

    @get:Rule
    val coroutineRule = MainCoroutineRule()

    private val application: Application = ApplicationProvider.getApplicationContext()

    private val prefs: SharedPreferences = setupTestPrefs("setup_view_model_test")

    private fun settings(): Settings = setupTestSettings(prefs)

    private fun settingsAt(step: SetupStep): Settings = settings().also { SetupFlowModel(it).jumpTo(step) }

    private fun microphoneName(initial: String?): MutableStateFlow<String?> = MutableStateFlow(initial)

    private fun viewModel(
        settings: Settings = settings(),
        name: MutableStateFlow<String?> = microphoneName("AirPods"),
        voiceLanguageChooser: VoiceLanguageChooser = object : VoiceLanguageChooser {
            override fun choose(language: String) = Unit
        },
        wakeWordSignal: SetupWakeWordSignal = FakeWakeWordSignal(),
        downloadStatus: SetupDownloadStatus = FakeDownloadStatus(),
        handoff: SetupPracticeHandoff = FakePracticeHandoff(),
        playerFactory: SetupPracticePlayerFactory = SetupPracticePlayerFactory { FakePracticePlayer() },
    ): SetupViewModel {
        val microphoneStatus = object : ExternalMicrophoneStatus {
            override val name = name
        }
        return SetupViewModel(
            application,
            settings,
            microphoneStatus,
            voiceLanguageChooser,
            wakeWordSignal,
            downloadStatus,
            handoff,
            playerFactory,
        )
    }

    private class FakeDownloadStatus : SetupDownloadStatus {
        val emissions = MutableStateFlow(SetupDownloadProgress(percent = 0, ready = false))
        override val progress: kotlinx.coroutines.flow.StateFlow<SetupDownloadProgress> = emissions
    }

    private class FakePracticeHandoff : SetupPracticeHandoff {
        private var handler: ((SetupPracticeCommand) -> Boolean)? = null
        override fun take(command: SetupPracticeCommand): Boolean = handler?.invoke(command) ?: false
        override fun install(handler: (SetupPracticeCommand) -> Boolean) {
            this.handler = handler
        }
        override fun clear() {
            handler = null
        }
    }

    private class FakePracticePlayer : SetupPracticePlayer {
        override var isCurrentlyPlaying: Boolean = false
        override var currentPositionSeconds: Double = 0.0
        override val isSeeking: Boolean = false
        var ended = 0
        override fun play() {
            isCurrentlyPlaying = true
        }
        override fun pause() {
            isCurrentlyPlaying = false
        }
        override fun skip(bySeconds: Int) {
            currentPositionSeconds += bySeconds
        }
        override fun end() {
            ended++
            isCurrentlyPlaying = false
        }
    }

    private class FakeWakeWordSignal : SetupWakeWordSignal {
        val emissions = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
        override val heard: kotlinx.coroutines.flow.Flow<Unit> = emissions
    }

    @Test
    fun `a resume on step 2 with no external microphone connected lands on step 1`() {
        val viewModel = viewModel(settings = settingsAt(SetupStep.Microphone), name = microphoneName(null))

        assertEquals(SetupStep.Headset, viewModel.step)
    }

    @Test
    fun `unplugging the headset while step 2 is up returns to step 1`() {
        val name = microphoneName("AirPods")
        val viewModel = viewModel(settings = settingsAt(SetupStep.Microphone), name = name)
        assertEquals(SetupStep.Microphone, viewModel.step)

        name.value = null

        assertEquals(SetupStep.Headset, viewModel.step)
        assertEquals(SetupStep.Headset, SetupFlowModel(settings()).step)
    }

    @Test
    fun `a headset unplugged on step 1 leaves step 1 where it is`() {
        val name = microphoneName("AirPods")
        val viewModel = viewModel(settings = settingsAt(SetupStep.Headset), name = name)

        name.value = null

        assertEquals(SetupStep.Headset, viewModel.step)
    }

    @Test
    fun `a microphone already allowed continues on the tap without a prompt`() {
        shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val viewModel = viewModel(settings = settingsAt(SetupStep.Microphone))

        assertFalse(viewModel.microphoneAllowTapped())

        assertEquals(SetupStep.WakeWord, viewModel.step)
    }

    @Test
    fun `a microphone not yet asked about prompts once on the tap`() {
        val viewModel = viewModel(settings = settingsAt(SetupStep.Microphone))

        assertEquals(true, viewModel.microphoneAllowTapped())
        assertEquals(false, viewModel.microphoneAllowTapped())
        assertEquals(SetupStep.Microphone, viewModel.step)
    }

    @Test
    fun `hearing the wake word on step 3 moves on to the practice step`() {
        val signal = FakeWakeWordSignal()
        val viewModel = viewModel(settings = settingsAt(SetupStep.WakeWord), wakeWordSignal = signal)
        assertEquals(SetupStep.WakeWord, viewModel.step)

        signal.emissions.tryEmit(Unit)
        coroutineRule.testDispatcher.scheduler.runCurrent()

        assertEquals(SetupStep.Commands, viewModel.step)
        assertEquals(true, viewModel.didHearYou)
    }

    @Test
    fun `a wake word heard while step 3 is not up leaves the flow where it is`() {
        val signal = FakeWakeWordSignal()
        val viewModel = viewModel(settings = settingsAt(SetupStep.Microphone), wakeWordSignal = signal)

        signal.emissions.tryEmit(Unit)
        coroutineRule.testDispatcher.scheduler.runCurrent()

        assertEquals(SetupStep.Microphone, viewModel.step)
        assertEquals(false, viewModel.didHearYou)
    }
}
