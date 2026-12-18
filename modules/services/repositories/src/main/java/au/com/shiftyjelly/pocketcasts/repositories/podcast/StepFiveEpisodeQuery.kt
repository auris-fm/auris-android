package au.com.shiftyjelly.pocketcasts.repositories.podcast

/**
 * The step-7 "chosen episode" query. The chosen episode is the newest episode of
 * the podcasts the user picked (or imported) at onboarding step 5 — never from
 * other synced subscriptions, and never a fallback to a different podcast.
 */
object StepFiveEpisodeQuery {

    /** The `queryAfterWhere` tail that selects the newest episode among the step-5
     *  picks, or null when the user picked nothing (step 7 then loads nothing). */
    fun chosenEpisodeQueryAfterWhere(podcastUuids: List<String>): String? {
        if (podcastUuids.isEmpty()) return null
        val literals = podcastUuids.joinToString(", ") { "'${it.replace("'", "")}'" }
        return "podcast_episodes.podcast_id IN ($literals) ORDER BY podcast_episodes.published_date DESC LIMIT 1"
    }
}
