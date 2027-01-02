package au.com.shiftyjelly.pocketcasts.repositories.sync

import android.content.Context
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The once-cap of the hold's background notification (docs/specs/accounts.md, After "Not
 * now"): at most ONE per hold episode, until the notice is opened or the user agrees.
 * [TermsHoldNotification] itself is the Android shell around this policy (permission check,
 * notification build); the cap is the behavior the spec fixes, so it is tested directly.
 */
@RunWith(org.robolectric.RobolectricTestRunner::class)
@Config(sdk = [33])
class TermsHoldNotificationPolicyTest {
    private val prefs = RuntimeEnvironment.getApplication()
        .getSharedPreferences("TermsAcceptanceTest", Context.MODE_PRIVATE)
    private val policy = TermsHoldNotificationPolicy(prefs)

    @Test
    fun `the first hold may post`() {
        assertTrue(policy.shouldPost())
    }

    @Test
    fun `a second hold posts nothing until the notice is opened`() {
        policy.onPosted()
        assertFalse(policy.shouldPost())

        policy.onNoticeOpened()
        assertTrue(policy.shouldPost())
    }

    @Test
    fun `the cap survives a restart, because the hold does`() {
        policy.onPosted()
        val restarted = TermsHoldNotificationPolicy(prefs)

        assertFalse(restarted.shouldPost())
    }
}
