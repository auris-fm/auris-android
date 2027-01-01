package au.com.shiftyjelly.pocketcasts.account.viewmodel

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Google button cannot work while no client ID is configured: it renders disabled with the
 * device note (docs/specs/accounts.md#apps).
 *
 * The shipped ID is a compile-time constant, so the rule is tested through the same predicate
 * [GoogleSignInButtonViewModel.googleSignInAvailability] uses rather than through it directly,
 * which would additionally need Google Play Services on the test device.
 */
class GoogleSignInConfiguredTest {

    @Test
    fun `no client ID means no button`() {
        assertFalse(GoogleSignInButtonViewModel.isGoogleSignInConfigured(null))
        assertFalse(GoogleSignInButtonViewModel.isGoogleSignInConfigured(""))
        // A whitespace-only value is a misconfiguration, not a client ID; posting a token request
        // with it would fail at the service rather than hide the button.
        assertFalse(GoogleSignInButtonViewModel.isGoogleSignInConfigured("   "))
    }

    @Test
    fun `a configured client ID shows the button`() {
        assertTrue(GoogleSignInButtonViewModel.isGoogleSignInConfigured("1234.apps.googleusercontent.com"))
    }
}
