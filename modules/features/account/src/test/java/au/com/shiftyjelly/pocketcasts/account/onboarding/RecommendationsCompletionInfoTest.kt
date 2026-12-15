package au.com.shiftyjelly.pocketcasts.account.onboarding

import au.com.shiftyjelly.pocketcasts.account.onboarding.upgrade.OnboardingFlowRoutes
import au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Review round 2: recommendations completing must be covered by a test. In the
 * intro flow, step 5's completion lands on step 6 — the sign-in page, saved as
 * `Account` so a resume can reach it. Every other onboarding flow keeps its
 * sign-up path and persists nothing.
 */
class RecommendationsCompletionInfoTest {

    @Test
    fun `intro flow completes onto the sign-in step and route`() {
        val (stepToSave, destination) = recommendationsCompletionInfo(OnboardingFlow.InitialOnboarding)
        assertEquals(IntroStep.Account, stepToSave)
        assertEquals(OnboardingFlowRoutes.LOG_IN_OR_SIGN_UP, destination)
    }

    @Test
    fun `other flows keep the sign-up route and save nothing`() {
        for (flow in listOf(
            OnboardingFlow.Welcome,
            OnboardingFlow.LoggedOut,
            OnboardingFlow.AccountUpgrade,
        )) {
            val (stepToSave, destination) = recommendationsCompletionInfo(flow)
            assertNull("no step should be persisted for $flow", stepToSave)
            assertEquals(OnboardingFlowRoutes.ROUTE_SIGN_UP, destination)
        }
    }
}
