package au.com.shiftyjelly.pocketcasts.account.onboarding

import au.com.shiftyjelly.pocketcasts.account.onboarding.upgrade.OnboardingFlowRoutes
import au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingFlow
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Recommendations completing must be covered by a test: the setup flow lands on the sign-in page;
 * every other onboarding flow keeps its sign-up path.
 */
class RecommendationsCompletionInfoTest {

    @Test
    fun `setup flow completes onto the sign-in route`() {
        assertEquals(
            OnboardingFlowRoutes.LOG_IN_OR_SIGN_UP,
            recommendationsCompletionInfo(OnboardingFlow.InitialOnboarding),
        )
    }

    @Test
    fun `other flows keep the sign-up route`() {
        for (flow in listOf(
            OnboardingFlow.Welcome,
            OnboardingFlow.LoggedOut,
            OnboardingFlow.AccountUpgrade,
        )) {
            assertEquals(
                "wrong destination for $flow",
                OnboardingFlowRoutes.ROUTE_SIGN_UP,
                recommendationsCompletionInfo(flow),
            )
        }
    }
}
