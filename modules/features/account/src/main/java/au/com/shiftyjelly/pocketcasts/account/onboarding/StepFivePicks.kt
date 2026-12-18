package au.com.shiftyjelly.pocketcasts.account.onboarding

import au.com.shiftyjelly.pocketcasts.preferences.Settings

/** Records step-5 picks so step 7 chooses only among the podcasts the user
 *  picked (or imported) in this flow. */
object StepFivePicks {
    fun add(settings: Settings, uuid: String) {
        val picks = settings.onboardingStepFivePodcastUuids.value.split(',').filter { it.isNotBlank() }
        settings.onboardingStepFivePodcastUuids.set((picks + uuid).distinct().joinToString(","), updateModifiedAt = false, commit = false)
    }

    fun remove(settings: Settings, uuid: String) {
        val picks = settings.onboardingStepFivePodcastUuids.value.split(',').filter { it.isNotBlank() && it != uuid }
        settings.onboardingStepFivePodcastUuids.set(picks.joinToString(","), updateModifiedAt = false, commit = false)
    }
}
