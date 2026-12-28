package au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions

import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.UserSetting
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupStep
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlRuleState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * Onboarding step 3 runs only the bundled wake-word stage, so on that step the gate's
 * `models_ready` rule is `Allowed` before the models are downloaded (voice-control-core.md: the
 * step-3 `ModelsReady` exception). Everywhere else the readiness report stands unchanged, and the
 * raw condition keeps reporting the real readiness for its other readers.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SetupModelsReadyRuleTest {

    private class FakeSetup {
        val step = MutableStateFlow(SetupStep.WakeWord.name)
        val done = MutableStateFlow(false)

        fun settings(): Settings {
            val stepSetting = mock<UserSetting<String>>()
            whenever(stepSetting.flow).thenReturn(step)
            val doneSetting = mock<UserSetting<Boolean>>()
            whenever(doneSetting.flow).thenReturn(done)
            val settings = mock<Settings>()
            whenever(settings.onboardingSetupStep).thenReturn(stepSetting)
            whenever(settings.onboardingSetupDone).thenReturn(doneSetting)
            whenever(settings.hasCompletedOnboarding()).thenAnswer { false }
            whenever(settings.onboardingSetupStep.value).thenAnswer { step.value }
            whenever(settings.onboardingSetupDone.value).thenAnswer { done.value }
            return settings
        }
    }

    @Test
    fun `step 3 allows the wake-word stage before the models are ready`() {
        val models = ModelsReadyCondition(isReady = false, failed = false)
        val rule = SetupModelsReadyRule(models, SetupAllowsListeningCondition(FakeSetup().settings()))

        assertEquals(VoiceControlRuleState.Allowed, rule.evaluate())
        assertEquals("the rule keeps the gate's models_ready id", "models_ready", rule.id)
    }

    @Test
    fun `a listening setup step other than step 3 still waits for the models`() {
        val fake = FakeSetup()
        fake.step.value = SetupStep.Account.name
        val models = ModelsReadyCondition(isReady = false, failed = false)
        val rule = SetupModelsReadyRule(models, SetupAllowsListeningCondition(fake.settings()))

        val state = rule.evaluate()
        assertTrue("step 4 requires the downloaded models", state is VoiceControlRuleState.Unknown)
        assertEquals("models_loading", (state as VoiceControlRuleState.Unknown).reason)
    }

    @Test
    fun `a failed download still blocks outside step 3`() {
        val fake = FakeSetup()
        fake.step.value = SetupStep.Account.name
        val models = ModelsReadyCondition(isReady = false, failed = true)
        val rule = SetupModelsReadyRule(models, SetupAllowsListeningCondition(fake.settings()))

        val state = rule.evaluate()
        assertTrue(state is VoiceControlRuleState.Blocked)
        assertEquals("model_download_failed", (state as VoiceControlRuleState.Blocked).reason)
    }

    @Test
    fun `outside setup the raw readiness report stands`() {
        val fake = FakeSetup()
        fake.done.value = true
        val models = ModelsReadyCondition(isReady = false, failed = false)
        val rule = SetupModelsReadyRule(models, SetupAllowsListeningCondition(fake.settings()))

        assertTrue(rule.evaluate() is VoiceControlRuleState.Unknown)
    }

    @Test
    fun `the raw condition is not changed by the exception`() {
        val models = ModelsReadyCondition(isReady = false, failed = false)
        SetupModelsReadyRule(models, SetupAllowsListeningCondition(FakeSetup().settings()))

        // Other readers (the TTS pre-warmer) consult the raw condition's published state: it
        // still reports the real readiness, not the step-3 exception.
        assertTrue(models.state.value is VoiceControlRuleState.Unknown)
    }

    @Test
    fun `leaving step 3 closes the exception again`() = runTest {
        val fake = FakeSetup()
        val models = ModelsReadyCondition(isReady = false, failed = false)
        // An unconfined scope delivers the flow updates inline.
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler))
        val setup = SetupAllowsListeningCondition(fake.settings(), scope = scope)
        val rule = SetupModelsReadyRule(models, setup, scope)
        assertEquals(VoiceControlRuleState.Allowed, rule.state.value)

        fake.step.value = SetupStep.Account.name

        assertTrue(rule.state.value is VoiceControlRuleState.Unknown)
    }

    @Test
    fun `a non-wake-word setup step allows once the download the condition follows reaches ready`() = runTest {
        val fake = FakeSetup()
        fake.step.value = SetupStep.Account.name
        val download = MutableStateFlow<au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState>(
            au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState.Downloading(40),
        )
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler))
        val models = ModelsReadyCondition.following(download, scope)
        val rule = SetupModelsReadyRule(models, SetupAllowsListeningCondition(fake.settings(), scope = scope), scope)
        assertTrue("step 4 blocks while the download runs", rule.state.value is VoiceControlRuleState.Unknown)

        download.value = au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState.Ready

        assertEquals("the gate allows once the download lands", VoiceControlRuleState.Allowed, rule.state.value)
    }
}
