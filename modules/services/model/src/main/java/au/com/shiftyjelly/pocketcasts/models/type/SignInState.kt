package au.com.shiftyjelly.pocketcasts.models.type

import au.com.shiftyjelly.pocketcasts.payment.SubscriptionTier
import com.automattic.eventhorizon.UserType
import java.time.Instant

/**
 * The signed-in state of the account, plus the entitlement decisions.
 *
 * Two layers live here and must not be confused:
 *
 * - The **raw tier** (`isSignedInAsPlus`, `isSignedInAsPatron`,
 *   `isSignedInAsPaid`, `isExpiredTrial`, `analyticsValue`) reports the
 *   subscription the account actually holds at Pocket Casts. Analytics and
 *   logging read this layer so reporting stays truthful.
 *
 * - The **entitlement** (`isSignedInAsPlusOrPatron`, `isSignedInAsFree`,
 *   `isNoAccountOrFree`) is one decision (accounts.md): every Pocket Casts
 *   Plus feature is granted, signed in or not, and nothing reads as free.
 *   Feature gating reads this layer only.
 *
 * Server-dependent features (file uploads, generated transcripts and
 * chapters, bookmark sync, year-in-review sync) are additionally hard off in
 * code wherever they would call Pocket Casts, so the entitlement alone never
 * turns them on.
 */
sealed interface SignInState {
    val isSignedIn: Boolean

    val isSignedInAsFree: Boolean
        get() = false

    val isSignedOut: Boolean
        get() = !isSignedIn

    val isNoAccountOrFree: Boolean
        get() = false

    /** Raw tier: the subscription this account actually holds. */
    val isSignedInAsPlus: Boolean

    /** Raw tier: the subscription this account actually holds. */
    val isSignedInAsPatron: Boolean

    /** Entitlement: always granted. See the class documentation. */
    val isSignedInAsPlusOrPatron: Boolean
        get() = true

    /** Raw tier: true only when the account holds a paid subscription. */
    val isSignedInAsPaid: Boolean

    /** Raw tier: true only for an expired trial subscription. */
    val isExpiredTrial: Boolean

    val analyticsValue: UserType

    data class SignedIn(
        val email: String,
        val subscription: Subscription?,
    ) : SignInState {
        override val isSignedIn
            get() = true

        override val isSignedInAsPlus
            get() = subscription?.tier == SubscriptionTier.Plus

        override val isSignedInAsPatron: Boolean
            get() = subscription?.tier == SubscriptionTier.Patron

        override val isSignedInAsPaid: Boolean
            get() = subscription?.platform?.isPaid == true

        override val isExpiredTrial: Boolean
            get() = subscription?.platform == SubscriptionPlatform.Gift && subscription.expiryDate < Instant.now()

        override val analyticsValue: UserType
            get() = if (subscription == null) {
                UserType.Free
            } else {
                UserType.Paid
            }
    }

    data object SignedOut : SignInState {
        override val isSignedIn
            get() = false

        override val isSignedInAsPlus
            get() = false

        override val isSignedInAsPatron: Boolean
            get() = false

        override val isSignedInAsPaid: Boolean
            get() = false

        override val isExpiredTrial: Boolean
            get() = false

        override val analyticsValue: UserType
            get() = UserType.Unsigned
    }
}
