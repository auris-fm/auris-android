package au.com.shiftyjelly.pocketcasts.voicecontrol.service

import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.UserSetting
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.SetupAllowsListeningCondition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * A `SetupAllowsListeningCondition` for the service harnesses: setup finished (completed
 * onboarding, no stored step), so the condition allows listening and the gate behaves as it did
 * before setup's own rule existed.
 */
fun finishedSetupCondition(): SetupAllowsListeningCondition = setupAllowsListeningCondition(step = MutableStateFlow(""))

/**
 * The same condition over a stored setup step's flow, for the tests that move through setup.
 * [onboardingCompleted] false is an install still inside first-run setup; [scope] is the
 * condition's own flow scope (pass a test-driven one when the test checks how it reacts).
 */
fun setupAllowsListeningCondition(
    step: MutableStateFlow<String>,
    onboardingCompleted: Boolean = true,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    done: MutableStateFlow<Boolean> = MutableStateFlow(false),
): SetupAllowsListeningCondition {
    val stepSetting = mock<UserSetting<String>>()
    whenever(stepSetting.flow).thenReturn(step)
    val doneSetting = mock<UserSetting<Boolean>>()
    whenever(doneSetting.flow).thenReturn(done)
    val settings = mock<Settings>()
    whenever(settings.onboardingSetupStep).thenReturn(stepSetting)
    whenever(settings.onboardingSetupDone).thenReturn(doneSetting)
    whenever(settings.hasCompletedOnboarding()).thenReturn(onboardingCompleted)
    return SetupAllowsListeningCondition(settings, scope = scope)
}
