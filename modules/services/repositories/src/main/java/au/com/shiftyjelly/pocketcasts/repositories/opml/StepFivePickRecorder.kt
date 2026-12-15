package au.com.shiftyjelly.pocketcasts.repositories.opml

import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.repositories.podcast.PodcastManager
import javax.inject.Inject

/** Records step-5 picks for an OPML import started from the intro flow: once
 *  the import's subscriptions are in the database, every subscribed podcast is
 *  a pick, so the step-7 chosen episode comes from the import (spec's item-6
 *  ruling, review round 3: the deep-link import path must record too). */
class StepFivePickRecorder @Inject constructor(
    private val podcastManager: PodcastManager,
    private val settings: Settings,
) {
    /** Merges the podcasts the import subscribed with the picks already
     *  recorded earlier in the flow, distinct and order-stable. */
    fun mergedPicks(current: String, imported: List<String>): String = (current.split(',').filter { it.isNotBlank() } + imported).distinct().joinToString(",")

    fun record() {
        val imported = podcastManager.findSubscribedBlocking().map { it.uuid }
        settings.onboardingStepFivePodcastUuids.set(
            mergedPicks(settings.onboardingStepFivePodcastUuids.value, imported),
            updateModifiedAt = false,
            commit = false,
        )
    }
}
