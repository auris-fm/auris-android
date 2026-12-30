package au.com.shiftyjelly.pocketcasts.account.onboarding.upgrade

import au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The password screens are kept as files but must be unreachable: every signed-out
 * onboarding entry lands on the Auris emailed-code sign-in (ROUTE_SIGN_UP), and the
 * nav graph exposes no route into the password screens. An upstream edit that
 * reintroduces a route constant or a password start destination fails here.
 */
@RunWith(RobolectricTestRunner::class)
class RetiredOnboardingRoutesUnreachableTest {

    @Test
    fun `every signed-out entry lands on the emailed-code sign-in`() {
        val signedOutFlows = listOf(
            OnboardingFlow.Welcome,
            OnboardingFlow.PlusAccountUpgradeNeedsLogin,
            OnboardingFlow.EngageSdk,
            OnboardingFlow.AccountEncouragement,
            OnboardingFlow.LoggedOut,
            OnboardingFlow.DeviceApproval,
            OnboardingFlow.EpisodeChatSignIn,
            OnboardingFlow.ReferralLoginOrSignUp,
        )
        for (flow in signedOutFlows) {
            assertEquals(
                "$flow must start on the emailed-code sign-in",
                OnboardingFlowRoutes.ROUTE_SIGN_UP,
                OnboardingFlowRoutes.startDestination(flow),
            )
        }
    }

    @Test
    fun `the nav graph exposes no password route`() {
        // The route constants that led into the password screens are gone; the only
        // string constants the routes object declares are the ones that remain reachable.
        val constants = OnboardingFlowRoutes::class.java.getDeclaredFields()
            .filter { java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == String::class.java }
            .map {
                it.isAccessible = true
                it.get(null) as String
            }
            .toSet()
        val allowed = setOf(
            OnboardingFlowRoutes.ROUTE_SETUP,
            OnboardingFlowRoutes.ROUTE_SIGN_UP,
            OnboardingFlowRoutes.PlusUpgrade.SOURCE_ARGUMENT_KEY,
            OnboardingFlowRoutes.PlusUpgrade.FORCE_PURCHASE_ARGUMENT_KEY,
            OnboardingFlowRoutes.PlusUpgrade.ROUTE,
            OnboardingFlowRoutes.PlusUpgrade.routeWithSource(OnboardingUpgradeSourceForTest.value),
        )
        val retired = constants - allowed
        assertTrue(
            "routes back into the password screens came back: $retired",
            retired.isEmpty(),
        )
    }
}

private object OnboardingUpgradeSourceForTest {
    val value = au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingUpgradeSource.PROFILE
}
