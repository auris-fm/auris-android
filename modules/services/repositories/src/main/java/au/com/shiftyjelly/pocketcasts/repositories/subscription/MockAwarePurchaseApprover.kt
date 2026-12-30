package au.com.shiftyjelly.pocketcasts.repositories.subscription

import au.com.shiftyjelly.pocketcasts.payment.PaymentResult
import au.com.shiftyjelly.pocketcasts.payment.PaymentResultCode
import au.com.shiftyjelly.pocketcasts.payment.Purchase
import au.com.shiftyjelly.pocketcasts.payment.PurchaseApprover
import au.com.shiftyjelly.pocketcasts.payment.mock.MockPaymentDataSource
import javax.inject.Inject

// Mock purchases carry a fake token, so they are approved locally. Real purchases have nowhere
// to go: Auris has no store, so there is no purchase endpoint to approve them against.
class MockAwarePurchaseApprover @Inject constructor() : PurchaseApprover {
    override suspend fun approve(purchase: Purchase): PaymentResult<Purchase> {
        if (purchase.token == MockPaymentDataSource.MOCK_PURCHASE_TOKEN) {
            return PaymentResult.Success(purchase)
        }
        return PaymentResult.Failure(code = PaymentResultCode.Error, message = "There is no store to approve a purchase against")
    }
}
