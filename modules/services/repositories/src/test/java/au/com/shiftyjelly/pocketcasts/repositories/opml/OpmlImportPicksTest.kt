package au.com.shiftyjelly.pocketcasts.repositories.opml

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Review round 2: podcasts imported at step 5 count as step-5 picks, so the
 * step-7 chosen episode comes from the import. The import merges what it
 * subscribed with the picks already recorded earlier in the flow.
 */
class OpmlImportPicksTest {

    @Test
    fun `imported podcasts join the existing picks`() {
        val merged = OpmlImportTask.mergedStepFivePicks(
            current = "aaa,bbb",
            imported = listOf("ccc", "ddd"),
        )
        assertEquals("aaa,bbb,ccc,ddd", merged)
    }

    @Test
    fun `overlapping podcasts are recorded once`() {
        val merged = OpmlImportTask.mergedStepFivePicks(
            current = "aaa,bbb",
            imported = listOf("bbb", "ccc", "bbb"),
        )
        assertEquals("aaa,bbb,ccc", merged)
    }

    @Test
    fun `import without earlier picks records only the import`() {
        val merged = OpmlImportTask.mergedStepFivePicks(
            current = "",
            imported = listOf("ccc", "ddd"),
        )
        assertEquals("ccc,ddd", merged)
    }

    @Test
    fun `import with no subscriptions leaves the picks alone`() {
        val merged = OpmlImportTask.mergedStepFivePicks(
            current = "aaa",
            imported = emptyList(),
        )
        assertEquals("aaa", merged)
    }
}
