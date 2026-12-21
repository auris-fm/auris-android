package au.com.shiftyjelly.pocketcasts.analytics

import com.automattic.eventhorizon.SearchEmptyResultsEvent
import com.automattic.eventhorizon.SearchFailedEvent
import com.automattic.eventhorizon.SearchPredictiveFailedEvent
import com.automattic.eventhorizon.SearchPredictiveTermTappedEvent
import com.automattic.eventhorizon.SearchPredictiveViewAllTappedEvent
import com.automattic.eventhorizon.SourceViewType

/**
 * Search analytics events, built in one place so no call site can put the typed text
 * into one. The search text belongs to the person who typed it: analytics records that
 * a search failed, never what was searched for.
 */
object SearchEventFactory {
    fun searchFailed(source: SourceViewType): SearchFailedEvent = SearchFailedEvent(
        source = source,
        // The SDK's event takes a term; the app never has one to give it.
        term = "",
    )

    fun emptyResults(source: SourceViewType): SearchEmptyResultsEvent = SearchEmptyResultsEvent(
        source = source,
        // Same reason as above: the event carries a term, the app never supplies one.
        term = "",
    )

    fun predictiveFailed(source: SourceViewType): SearchPredictiveFailedEvent =
        SearchPredictiveFailedEvent(source = source, term = "")

    fun predictiveTermTapped(source: SourceViewType): SearchPredictiveTermTappedEvent =
        SearchPredictiveTermTappedEvent(source = source, term = "")

    fun predictiveViewAllTapped(source: SourceViewType): SearchPredictiveViewAllTappedEvent =
        SearchPredictiveViewAllTappedEvent(source = source, term = "")
}