package au.com.shiftyjelly.pocketcasts.profile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The account screen offers what the account service can actually do.
 *
 * Change avatar, change email, change password, upgrade, patron upgrade and cancel are Pocket
 * Casts account management. The account service has none of them: there is no password (sign-in
 * is a Google credential or an emailed code), no gravatar (the avatar-editor link sent the
 * account's email to gravatar.com), and no subscription or email change. Leaving the rows visible
 * would offer the user an action that can only fail, on an account it does not belong to.
 *
 * The rows no longer exist as enum entries at all, so there is no flag that could bring one back.
 */
class AccountSectionsRetirementTest {

    @Test
    fun `the retired rows no longer exist as sections`() {
        for (retired in listOf(
            "ChangeAvatar",
            "ChangeEmail",
            "ChangePassword",
            "UpgradeToPatron",
            "CancelSubscription",
        )) {
            assertFalse(
                "AccountSection.$retired is retired and must not come back",
                AccountSection.entries.any { it.name == retired },
            )
        }
    }

    @Test
    fun `the actions the account service does support stay`() {
        val available = AccountSectionsState(isSubscribedToNewsLetter = false).availableSections

        assertTrue("signed-out and delete are the account's own operations", AccountSection.SignOut in available)
        assertTrue(AccountSection.DeleteAccount in available)
        assertTrue(AccountSection.PrivacyPolicy in available)
        assertTrue(AccountSection.TermsOfUse in available)
        assertTrue(AccountSection.Newsletter in available)
    }
}
