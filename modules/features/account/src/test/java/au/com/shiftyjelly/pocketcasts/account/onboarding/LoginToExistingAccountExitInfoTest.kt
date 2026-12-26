package au.com.shiftyjelly.pocketcasts.account.onboarding

import au.com.shiftyjelly.pocketcasts.payment.BillingCycle
import au.com.shiftyjelly.pocketcasts.payment.SubscriptionTier
import au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingExitInfo
import au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingFlow
import au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingUpgradeSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Signing in to an EXISTING account at step 6 of the intro flow must land IN
 *  THE APP (step 7), like the new-account and Not-now paths — not on the Plus
 *  upsell. Other flows keep their previous exits. */
class LoginToExistingAccountExitInfoTest {

    @Test
    fun `intro flow sign-in goes into the app`() {
        assertEquals(OnboardingExitInfo.IntoApp, loginToExistingAccountExitInfo(OnboardingFlow.InitialOnboarding))
    }

    @Test
    fun `other direct flows keep their exits`() {
        assertEquals(OnboardingExitInfo.ShowPlusPromotion, loginToExistingAccountExitInfo(OnboardingFlow.LoggedOut))
        assertEquals(OnboardingExitInfo.ShowPlusPromotion, loginToExistingAccountExitInfo(OnboardingFlow.AccountEncouragement))
        assertEquals(OnboardingExitInfo.ShowPlusPromotion, loginToExistingAccountExitInfo(OnboardingFlow.EngageSdk))
        assertEquals(OnboardingExitInfo.Simple, loginToExistingAccountExitInfo(OnboardingFlow.ReferralLoginOrSignUp))
        assertEquals(OnboardingExitInfo.Simple, loginToExistingAccountExitInfo(OnboardingFlow.DeviceApproval))
        assertEquals(OnboardingExitInfo.Simple, loginToExistingAccountExitInfo(OnboardingFlow.EpisodeChatSignIn))
    }

    @Test
    fun `upgrade flows navigate to the upsell instead of exiting`() {
        assertNull(
            loginToExistingAccountExitInfo(
                OnboardingFlow.PlusAccountUpgrade(
                    source = OnboardingUpgradeSource.BLOGS,
                    preselectedTier = SubscriptionTier.Plus,
                    preselectedBillingCycle = BillingCycle.Monthly,
                ),
            ),
        )
        assertNull(loginToExistingAccountExitInfo(OnboardingFlow.PatronAccountUpgrade(source = OnboardingUpgradeSource.THEMES)))
        assertNull(loginToExistingAccountExitInfo(OnboardingFlow.PlusAccountUpgradeNeedsLogin))
        assertNull(loginToExistingAccountExitInfo(OnboardingFlow.Upsell(source = OnboardingUpgradeSource.THEMES)))
        assertNull(loginToExistingAccountExitInfo(OnboardingFlow.AccountUpgrade))
    }
}
