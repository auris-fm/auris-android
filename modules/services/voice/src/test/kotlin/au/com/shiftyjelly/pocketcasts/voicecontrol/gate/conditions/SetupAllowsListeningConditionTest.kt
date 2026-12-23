package au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions

import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.UserSetting
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupStep
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlRuleGroup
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
 * `SetupAllowsListening` (voice-control-core.md): first-run setup is finished, or the user is on
 * an onboarding practice step (3 or 4). Steps 1, 2 and 5 never listen.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SetupAllowsListeningConditionTest {

    private class FakeSetup {
        val step = MutableStateFlow("")
        val done = MutableStateFlow(false)
        var onboardingCompleted = false

        fun settings(): Settings {
            val stepSetting = mock<UserSetting<String>>()
            whenever(stepSetting.flow).thenReturn(step)
            val doneSetting = mock<UserSetting<Boolean>>()
            whenever(doneSetting.flow).thenReturn(done)
            val settings = mock<Settings>()
            whenever(settings.onboardingSetupStep).thenReturn(stepSetting)
            whenever(settings.onboardingSetupDone).thenReturn(doneSetting)
            whenever(settings.hasCompletedOnboarding()).thenAnswer { onboardingCompleted }
            whenever(settings.onboardingSetupStep.value).thenAnswer { step.value }
            whenever(settings.onboardingSetupDone.value).thenAnswer { done.value }
            return settings
        }
    }

    @Test
    fun `step 3 and step 4 allow listening`() {
        for (step in listOf(SetupStep.WakeWord, SetupStep.Commands)) {
            val fake = FakeSetup()
            fake.step.value = step.name
            fake.onboardingCompleted = false
            val condition = SetupAllowsListeningCondition(fake.settings())

            assertEquals("step ${step.name} allows listening", VoiceControlRuleState.Allowed, condition.evaluate())
            assertEquals("step ${step.name} allows listening in the gate", VoiceControlRuleState.Allowed, condition.state.value)
        }
    }

    @Test
    fun `the opening and steps 1, 2 and 5 do not allow listening`() {
        for (step in listOf("", SetupStep.Headset.name, SetupStep.Microphone.name, SetupStep.Account.name)) {
            val fake = FakeSetup()
            fake.step.value = step
            fake.onboardingCompleted = false
            val condition = SetupAllowsListeningCondition(fake.settings())

            val state = condition.evaluate()
            assertTrue("step '$step' must not allow listening", state is VoiceControlRuleState.Blocked)
            assertEquals("setup_not_finished", (state as VoiceControlRuleState.Blocked).reason)
        }
    }

    @Test
    fun `a finished setup allows listening from any stored step`() {
        val fake = FakeSetup()
        fake.step.value = SetupStep.Account.name
        fake.done.value = true
        val condition = SetupAllowsListeningCondition(fake.settings())

        assertEquals(VoiceControlRuleState.Allowed, condition.evaluate())
    }

    @Test
    fun `an upgraded install with no setup keys and completed onboarding allows listening`() {
        val fake = FakeSetup()
        fake.step.value = ""
        fake.onboardingCompleted = true
        val condition = SetupAllowsListeningCondition(fake.settings())

        assertEquals(VoiceControlRuleState.Allowed, condition.evaluate())
    }

    @Test
    fun `a signed-in user with a stored step is finished, not blocked`() {
        // Setup is never presented to a signed-in user (SetupLaunch.shouldOpen): the step they
        // left behind must not hold voice back for good.
        val fake = FakeSetup()
        fake.step.value = SetupStep.Microphone.name
        fake.onboardingCompleted = false
        val condition = SetupAllowsListeningCondition(fake.settings(), isLoggedIn = { true })

        assertEquals(VoiceControlRuleState.Allowed, condition.evaluate())
    }

    @Test
    fun `a signed-in user on a first run is finished too`() {
        val fake = FakeSetup()
        fake.step.value = ""
        fake.onboardingCompleted = false
        val condition = SetupAllowsListeningCondition(fake.settings(), isLoggedIn = { true })

        assertEquals(VoiceControlRuleState.Allowed, condition.evaluate())
    }

    @Test
    fun `the rule reports from the Setup group under its own id`() {
        val condition = SetupAllowsListeningCondition(FakeSetup().settings())
        assertEquals("setup_allows_listening", condition.id)
        assertEquals(VoiceControlRuleGroup.Setup, condition.group)
    }

    @Test
    fun `moving from step 2 to step 3 flips the gate state`() = runTest {
        val fake = FakeSetup()
        fake.step.value = SetupStep.Microphone.name
        // An unconfined scope delivers the flow updates inline, so the test does not depend on
        // the scheduler running background work.
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler))
        val condition = SetupAllowsListeningCondition(fake.settings(), isLoggedIn = { false }, scope = scope)
        assertTrue(condition.state.value is VoiceControlRuleState.Blocked)

        fake.step.value = SetupStep.WakeWord.name
        // stateIn(Eagerly) collects on the test scope's dispatcher: let it run.
        advanceUntilIdle()

        assertEquals(VoiceControlRuleState.Allowed, condition.state.value)
    }
}
