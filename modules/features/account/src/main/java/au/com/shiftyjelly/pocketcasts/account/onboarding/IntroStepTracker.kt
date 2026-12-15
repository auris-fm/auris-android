package au.com.shiftyjelly.pocketcasts.account.onboarding

import androidx.lifecycle.ViewModel
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

/**
 * Persists the intro flow's last reached step so leaving the app mid-flow
 * resumes at the same step on the next launch. The persisted value is empty
 * once the flow is done; reaching step 7 marks it done.
 */
@HiltViewModel
class IntroStepTracker @Inject constructor(
    private val settings: Settings,
) : ViewModel() {

    /** The step to resume at, or null for a fresh start (or a finished flow). */
    fun resumeStep(): IntroStep? =
        settings.onboardingIntroStep.value
            .takeIf { it.isNotBlank() }
            ?.let { stored -> IntroStep.entries.firstOrNull { it.name == stored } }

    fun save(step: IntroStep) {
        settings.onboardingIntroStep.set(step.name, updateModifiedAt = false)
    }

    /** Clears the persisted step; used when the flow is done or exited. */
    fun clear() {
        settings.onboardingIntroStep.set("", updateModifiedAt = false)
    }
}
