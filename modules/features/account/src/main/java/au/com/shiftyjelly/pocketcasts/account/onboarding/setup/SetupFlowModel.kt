package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import au.com.shiftyjelly.pocketcasts.preferences.Settings

/** The five steps of first-run setup, in the order the onboarding spec fixes them. */
enum class SetupStep {
    Headset,
    Microphone,
    WakeWord,
    Commands,
    Account,
    ;

    /** The one-based number the progress bar shows ("Step N of 5"). */
    val number: Int get() = ordinal + 1

    companion object {
        /** How many steps setup has; the progress bar fills one segment per step. */
        val count: Int get() = entries.size
    }
}

/**
 * Which step the setup flow is on, the resume point, and whether the opening still has to play.
 * The resume point persists across launches; reaching the player ends the flow for good.
 */
class SetupFlowModel(private val settings: Settings) {

    /** The step the user is on. A done flow reads as [SetupStep.Headset] but never resumes. */
    var step: SetupStep = initialStep()
        private set

    private fun initialStep(): SetupStep {
        if (settings.onboardingSetupDone.value) return SetupStep.Headset
        val stored = settings.onboardingSetupStep.value
        return SetupStep.entries.firstOrNull { it.name == stored } ?: SetupStep.Headset
    }

    val stepNumber: Int get() = step.number

    val stepCount: Int get() = SetupStep.count

    val isDone: Boolean get() = settings.onboardingSetupDone.value

    /**
     * Setup has begun on this install, whatever step it is on. Written when the flow is
     * presented, so a kill during the opening or on step 1 still resumes rather than skipping
     * setup for good.
     */
    val hasStarted: Boolean get() = settings.onboardingSetupStep.value.isNotBlank()

    /** One stored fact for "setup started": the step it is on. */
    fun recordStarted() {
        saveStep(step)
    }

    val shouldPlayOpening: Boolean get() = !settings.onboardingSetupOpeningPlayed.value

    /** Moves to the next step, stopping at the last one. */
    fun advance() {
        val next = SetupStep.entries.getOrNull(step.ordinal + 1) ?: return
        jumpTo(next)
    }

    /** Moves straight to a step (for example "Listen without voice" jumping to the account step). */
    fun jumpTo(target: SetupStep) {
        step = target
        saveStep(target)
    }

    /**
     * Step 2 needs an external microphone connected. Without one the flow belongs on step 1 (its
     * waiting state says what is missing) — a resume at step 2 with no headset in, or a headset
     * unplugged while step 2 is up.
     */
    fun ensureExternalMicrophone(hasExternalMicrophone: Boolean) {
        if (!hasExternalMicrophone && step == SetupStep.Microphone) jumpTo(SetupStep.Headset)
    }

    /** The player opened: the flow is complete and its resume point is wiped. */
    fun markDone() {
        settings.onboardingSetupDone.set(true, updateModifiedAt = false)
        settings.onboardingSetupStep.set("", updateModifiedAt = false)
    }

    /** The opening finished (or reduce-motion showed the still lockup): never play it again. */
    fun markOpeningPlayed() {
        settings.onboardingSetupOpeningPlayed.set(true, updateModifiedAt = false)
    }

    private fun saveStep(target: SetupStep) {
        settings.onboardingSetupStep.set(target.name, updateModifiedAt = false)
    }
}
