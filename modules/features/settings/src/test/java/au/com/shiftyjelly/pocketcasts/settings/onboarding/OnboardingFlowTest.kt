package au.com.shiftyjelly.pocketcasts.settings.onboarding

import au.com.shiftyjelly.pocketcasts.payment.BillingCycle
import au.com.shiftyjelly.pocketcasts.payment.SubscriptionTier
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The entitlement grants every Plus feature, so every flow that only presents
 * the paywall is refused by `OnboardingActivity`; every other flow must stay
 * open.
 */
class OnboardingFlowTest {

    @Test
    fun `paywall only flows are marked paywall only`() {
        assertTrue(OnboardingFlow.Upsell(OnboardingUpgradeSource.UNKNOWN).isPaywallOnly)
        assertTrue(OnboardingFlow.UpsellSuggestedFolder(SuggestedFoldersAction.UseSuggestion).isPaywallOnly)
        assertTrue(OnboardingFlow.AccountUpgrade.isPaywallOnly)
        assertTrue(OnboardingFlow.PlusAccountUpgrade(OnboardingUpgradeSource.UNKNOWN, SubscriptionTier.Plus, BillingCycle.Yearly).isPaywallOnly)
        assertTrue(OnboardingFlow.PatronAccountUpgrade(OnboardingUpgradeSource.UNKNOWN).isPaywallOnly)
    }

    @Test
    fun `other flows are not marked paywall only`() {
        assertFalse(OnboardingFlow.InitialOnboarding.isPaywallOnly)
        assertFalse(OnboardingFlow.LoggedOut.isPaywallOnly)
        assertFalse(OnboardingFlow.Welcome.isPaywallOnly)
        assertFalse(OnboardingFlow.EngageSdk.isPaywallOnly)
        assertFalse(OnboardingFlow.DeviceApproval.isPaywallOnly)
        assertFalse(OnboardingFlow.EpisodeChatSignIn.isPaywallOnly)
        assertFalse(OnboardingFlow.PlusAccountUpgradeNeedsLogin.isPaywallOnly)
        assertFalse(OnboardingFlow.ReferralLoginOrSignUp.isPaywallOnly)
        assertFalse(OnboardingFlow.AccountEncouragement.isPaywallOnly)
    }
}
