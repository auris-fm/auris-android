package au.com.shiftyjelly.pocketcasts.preferences.voice

import au.com.shiftyjelly.pocketcasts.preferences.Settings

/**
 * What first-run setup lets the microphone do right now — the `SetupAllowsListening` condition
 * and the step-3 `ModelsReady` exception of voice-control-core.md, read from the stored setup
 * flow (onboarding.md "Listening during setup").
 */
enum class SetupListening {
    /** Setup is finished, or this install never ran one (an upgrade): the gate's own conditions decide. */
    Finished,

    /**
     * Step 3 (wake word): listening is allowed before the models (the bundled wake-word stage
     * needs none), and only that stage runs — a detection goes to the screen and nothing to
     * recognition, routing or the cloud.
     */
    WakeWord,

    /**
     * Step 4 (commands, the practice): listening is allowed; the practice runs the downloaded
     * models, so readiness is required as usual.
     */
    Commands,

    /** The opening, steps 1, 2 and 5: no listening at all. */
    NotAllowed,
    ;

    /** `SetupAllowsListening`: setup is finished, or the user is on a practice step (3 or 4). */
    val allowsListening: Boolean get() = this != NotAllowed

    /** The `ModelsReady` exception on step 3: the bundled wake-word stage runs before the download. */
    val allowsListeningBeforeModels: Boolean get() = this == WakeWord

    /** On step 3 only the bundled wake-word stage runs: a detection is reported to the screen. */
    val runsWakeWordStageOnly: Boolean get() = this == WakeWord

    companion object {
        /** The setup state as the app has it stored right now. */
        fun of(settings: Settings, isLoggedIn: Boolean): SetupListening = of(
            stepName = settings.onboardingSetupStep.value,
            done = settings.onboardingSetupDone.value,
            firstRunRequested = !settings.hasCompletedOnboarding(),
            isLoggedIn = isLoggedIn,
        )

        /**
         * [stepName] is the stored setup step's name, [done] whether setup finished,
         * [firstRunRequested] whether the app's own flag still says this install is on its first
         * run (its onboarding has not completed yet), and [isLoggedIn] whether the user is signed
         * in — setup is never presented to a signed-in user.
         */
        fun of(stepName: String, done: Boolean, firstRunRequested: Boolean, isLoggedIn: Boolean = false): SetupListening {
            // SETUP WILL NOT BE PRESENTED, so it must not hold voice back either: a signed-in user
            // (SetupLaunch.shouldOpen) or a finished setup never sees the flow again, and a step
            // left stored from before the sign-in would otherwise block listening for good.
            if (isLoggedIn) return Finished
            if (done) return Finished
            // First run, before the flow recorded a step: the opening never listens.
            val step = SetupStep.entries.firstOrNull { it.name == stepName }
            return when {
                step == SetupStep.WakeWord -> WakeWord

                step == SetupStep.Commands -> Commands

                step != null -> NotAllowed

                firstRunRequested -> NotAllowed

                // An upgraded install has no setup keys: the onboarding rule must not silence it.
                else -> Finished
            }
        }
    }
}
