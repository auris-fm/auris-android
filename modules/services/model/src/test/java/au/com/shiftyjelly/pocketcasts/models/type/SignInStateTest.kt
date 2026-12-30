package au.com.shiftyjelly.pocketcasts.models.type

import au.com.shiftyjelly.pocketcasts.payment.BillingCycle
import au.com.shiftyjelly.pocketcasts.payment.SubscriptionTier
import com.automattic.eventhorizon.UserType
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SignInStateTest {

    private val noSubscription = SignInState.SignedIn(
        email = "user@example.com",
        subscription = null,
    )

    private val freeSubscription = SignInState.SignedIn(
        email = "user@example.com",
        subscription = Subscription(
            tier = SubscriptionTier.Plus,
            billingCycle = BillingCycle.Monthly,
            platform = SubscriptionPlatform.Gift,
            expiryDate = Instant.now().minusSeconds(60),
            isAutoRenewing = false,
            giftDays = 0,
        ),
    )

    @Test
    fun `entitlement is granted without a subscription`() {
        assertTrue(noSubscription.isSignedInAsPlusOrPatron)
        assertFalse(noSubscription.isSignedInAsFree)
        assertFalse(noSubscription.isNoAccountOrFree)
    }

    @Test
    fun `entitlement is granted while signed out`() {
        assertTrue(SignInState.SignedOut.isSignedInAsPlusOrPatron)
        assertFalse(SignInState.SignedOut.isSignedInAsFree)
        assertFalse(SignInState.SignedOut.isNoAccountOrFree)
    }

    @Test
    fun `entitlement is granted with a subscription`() {
        assertTrue(freeSubscription.isSignedInAsPlusOrPatron)
        assertFalse(freeSubscription.isSignedInAsFree)
        assertFalse(freeSubscription.isNoAccountOrFree)
    }

    @Test
    fun `paid subscription state never reads as cancelable or expiring trial`() {
        // The account service grants no cancelable subscription and no expiring
        // trial: purchase and trial flows never exist.
        assertFalse(noSubscription.isSignedInAsPaid)
        assertFalse(noSubscription.isExpiredTrial)
        assertFalse(SignInState.SignedOut.isSignedInAsPaid)
        assertFalse(SignInState.SignedOut.isExpiredTrial)
    }

    @Test
    fun `analytics value keeps the real subscription`() {
        assertEquals(UserType.Paid, freeSubscription.analyticsValue)
        assertEquals(UserType.Free, noSubscription.analyticsValue)
        assertEquals(UserType.Unsigned, SignInState.SignedOut.analyticsValue)
    }
}
