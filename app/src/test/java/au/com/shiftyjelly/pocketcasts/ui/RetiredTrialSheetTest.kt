package au.com.shiftyjelly.pocketcasts.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The trial-finished sheet told a signed-in account its Pocket Casts trial had expired and it was
 * downgraded to free. Nothing downgrades any more, so the sheet must stay out of the app: this
 * scans MainActivity (the one place that shows it) and fails if it comes back.
 */
class RetiredTrialSheetTest {

    private val mainActivitySource: String by lazy {
        val file = File("src/main/java/au/com/shiftyjelly/pocketcasts/ui/MainActivity.kt")
        assertTrue("MainActivity source not found at ${file.absolutePath}", file.exists())
        file.readText()
    }

    @Test
    fun `the trial-finished sheet is gone`() {
        assertTrue(
            "TrialFinishedFragment came back in MainActivity",
            !mainActivitySource.contains("TrialFinishedFragment"),
        )
    }
}
