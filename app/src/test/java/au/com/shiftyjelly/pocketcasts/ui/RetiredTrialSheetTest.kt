package au.com.shiftyjelly.pocketcasts.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The trial-finished sheet told a signed-in account its Pocket Casts trial had expired and it was
 * downgraded to free. Nothing downgrades any more, so the sheet and everything that fed it must
 * stay out of the app: this scans the sources that held it and fails if any comes back.
 */
class RetiredTrialSheetTest {

    private val sourceRoots = listOf(
        "src/main/java/au/com/shiftyjelly/pocketcasts/ui/MainActivity.kt",
        "../modules/services/repositories/src/main/java/au/com/shiftyjelly/pocketcasts/repositories/subscription/SubscriptionManagerImpl.kt",
        "../modules/services/preferences/src/main/java/au/com/shiftyjelly/pocketcasts/preferences/Settings.kt",
    )

    private fun source(path: String): String {
        val file = File(path)
        assertTrue("source not found at ${file.absolutePath}", file.exists())
        return file.readText()
    }

    @Test
    fun `the trial-finished sheet is gone from MainActivity`() {
        assertTrue(
            "TrialFinishedFragment came back in MainActivity",
            !source(sourceRoots[0]).contains("TrialFinishedFragment"),
        )
        assertTrue(
            "shouldShowTrialFinished came back in MainActivity",
            !source(sourceRoots[0]).contains("shouldShowTrialFinished"),
        )
    }

    @Test
    fun `the stale trial state is no longer written`() {
        assertTrue(
            "SubscriptionManagerImpl writes the trial-finished flag again",
            !source(sourceRoots[1]).contains("TrialFinishedSeen"),
        )
        assertTrue(
            "Settings still carries the trial-finished flag",
            !source(sourceRoots[2]).contains("TrialFinishedSeen"),
        )
    }
}
