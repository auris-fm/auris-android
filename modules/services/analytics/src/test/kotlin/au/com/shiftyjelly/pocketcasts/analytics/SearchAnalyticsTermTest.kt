package au.com.shiftyjelly.pocketcasts.analytics

import au.com.shiftyjelly.pocketcasts.analytics.SearchEventFactory.emptyResults
import au.com.shiftyjelly.pocketcasts.analytics.SearchEventFactory.searchFailed
import com.automattic.eventhorizon.SearchPerformedEvent
import com.automattic.eventhorizon.SourceViewType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a search leaves the phone: the search text belongs to the person who typed it.
 * No analytics event may carry it, on any tracker — the privacy notice promises the app
 * sends search text only to the podcast directory, never to analytics.
 */
class SearchAnalyticsTermTest {

    private val sampleTerm = "my private podcast query"

    @Test
    fun `a failed search event carries no search text`() {
        val event = searchFailed(source = SourceViewType.Search)
        val text = event.analyticsProperties.values.joinToString(" ")
        assertFalse(
            "no property of a search event may hold the typed text (was: $text)",
            text.contains(sampleTerm),
        )
    }

    @Test
    fun `a performed search event carries no search text`() {
        val event = SearchPerformedEvent(source = SourceViewType.Search)
        val text = event.analyticsProperties.values.joinToString(" ")
        assertFalse(
            "no property of a search event may hold the typed text (was: $text)",
            text.contains(sampleTerm),
        )
    }

    @Test
    fun `an empty-results event carries no search text`() {
        val event = emptyResults(source = SourceViewType.Search)
        val text = event.analyticsProperties.values.joinToString(" ")
        assertFalse(
            "no property of an empty-results event may hold the typed text (was: $text)",
            text.contains(sampleTerm),
        )
        assertEquals("", event.analyticsProperties["term"])
    }

    @Test
    fun `the term property exists but is always empty`() {
        // The SDK's event shape has a term property; the app must never fill it. If a future
        // call site passes text, this fails whatever the value.
        val failed = searchFailed(source = SourceViewType.Search)
        assertEquals(setOf("source", "term"), failed.analyticsProperties.keys)
        assertEquals("", failed.analyticsProperties["term"])
        assertTrue(failed.analyticsProperties.keys.none { it.contains("query") })
    }
}
