package au.com.shiftyjelly.pocketcasts.profile

import au.com.shiftyjelly.pocketcasts.profile.winback.WinbackInitParams
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The account screen offers what the account service can actually do.
 *
 * Change email, change password and upgrade are Pocket Casts account management. The account
 * service has none of them: there is no password (sign-in is a Google credential or an emailed
 * code), and there is no subscription or email change. Leaving the rows visible would offer the
 * user an action that can only fail, on an account it does not belong to.
 *
 * They were previously gated on per-user flags. That is the wrong shape for a retirement: a flag
 * can be passed in as true, and then the row comes back for a screen that no longer exists.
 */
class AccountSectionsRetirementTest {

    private fun sections(
        canChangeCredentials: Boolean = true,
        canUpgradeAccount: Boolean = true,
        canCancelSubscription: Boolean = true,
        email: String? = "user@example.com",
    ) = AccountSectionsState(
        isSubscribedToNewsLetter = false,
        email = email,
        winbackInitParams = WinbackInitParams.Empty,
        canChangeCredentials = canChangeCredentials,
        canUpgradeAccount = canUpgradeAccount,
        canCancelSubscription = canCancelSubscription,
    ).availableSections

    @Test
    fun `password, email change and upgrade are never offered`() {
        // Every flag that used to control them at its most permissive: the retired rows must still
        // be absent, because there is nothing behind them to show.
        val available = sections(canChangeCredentials = true, canUpgradeAccount = true)

        assertFalse("the Gravatar avatar row is retired", AccountSection.ChangeAvatar in available)
        assertFalse("change email is retired", AccountSection.ChangeEmail in available)
        assertFalse("change password is retired", AccountSection.ChangePassword in available)
        assertFalse("upgrading is retired", AccountSection.UpgradeToPatron in available)
    }

    @Test
    fun `the actions the account service does support stay`() {
        val available = sections()

        assertTrue("signed-out and delete are the account's own operations", AccountSection.SignOut in available)
        assertTrue(AccountSection.DeleteAccount in available)
        assertTrue(AccountSection.PrivacyPolicy in available)
        assertTrue(AccountSection.TermsOfUse in available)
    }

    @Test
    fun `cancelling is retired as well`() {
        // A Pocket Casts subscription belongs to the Pocket Casts app's package: Play's
        // subscription page cancels it. And the only account that could carry one is a Pocket Casts
        // session, which the process-start discard removes before settings render.
        assertFalse(AccountSection.CancelSubscription in sections(canCancelSubscription = true))
    }
}
