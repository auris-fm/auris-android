package au.com.shiftyjelly.pocketcasts.payment.billing

import android.app.Activity
import au.com.shiftyjelly.pocketcasts.payment.BillingCycle
import au.com.shiftyjelly.pocketcasts.payment.PaymentResult
import au.com.shiftyjelly.pocketcasts.payment.SubscriptionPlan
import au.com.shiftyjelly.pocketcasts.payment.SubscriptionTier
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Auris has no store: a real billing flow would charge the user for a purchase nothing can
 * acknowledge. The billing data source refuses before any connection is made, so the upgrade
 * row and the upsell deep link can never start Google Play billing.
 */
@RunWith(RobolectricTestRunner::class)
class BillingLaunchRefusedTest {

    @Test
    fun `launchBillingFlow fails without starting a billing flow`() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val dataSource = BillingPaymentDataSource(context, listeners = emptySet())

        val result = dataSource.launchBillingFlow(SubscriptionPlan.Key(SubscriptionTier.Plus, BillingCycle.Monthly, offer = null), activity = mock<Activity>())

        assertTrue("expected a refusal, got $result", result is PaymentResult.Failure)
        assertEquals("There is no store to purchase from", (result as PaymentResult.Failure).message)
    }
}
