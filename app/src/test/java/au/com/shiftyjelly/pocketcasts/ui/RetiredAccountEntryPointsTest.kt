package au.com.shiftyjelly.pocketcasts.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Entry points into the retired Pocket Casts account screens must stay cut. This scans the
 * MainActivity source (the one place that routes every bottom sheet, deep link and sign-out
 * flow) and fails if any retired entry point comes back, so the screens stay unreachable even
 * though the files behind them are kept.
 */
class RetiredAccountEntryPointsTest {

    private val mainActivitySource: String by lazy {
        val file = File("src/main/java/au/com/shiftyjelly/pocketcasts/ui/MainActivity.kt")
        assertTrue("MainActivity source not found at ${file.absolutePath}", file.exists())
        file.readText()
    }

    @Test
    fun `the tablet account-benefits sheet is gone - onboarding is the only signed-out entry`() {
        assertTrue(
            "AccountBenefitsFragment came back in MainActivity",
            !mainActivitySource.contains("AccountBenefitsFragment"),
        )
    }

    @Test
    fun `the trial-finished sheet that led to the register endpoint is gone`() {
        assertTrue(
            "TrialFinishedFragment came back in MainActivity",
            !mainActivitySource.contains("TrialFinishedFragment"),
        )
    }

    @Test
    fun `no account-activity upgrade launch remains in MainActivity`() {
        assertTrue(
            "AccountActivity.newUpgradeInstance came back in MainActivity",
            !mainActivitySource.contains("newUpgradeInstance"),
        )
    }

    @Test
    fun `the referral claim deep link is gone`() {
        assertTrue(
            "openReferralClaim came back in MainActivity",
            !mainActivitySource.contains("openReferralClaim"),
        )
    }
}
