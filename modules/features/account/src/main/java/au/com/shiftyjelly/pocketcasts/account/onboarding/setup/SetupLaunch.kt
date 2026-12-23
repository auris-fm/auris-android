package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import au.com.shiftyjelly.pocketcasts.preferences.Settings

/**
 * Whether this launch opens first-run setup.
 *
 * The decision lives here, away from the view, so it can be driven with the same persisted state
 * an upgraded install or a killed setup leaves behind.
 */
sealed interface SetupLaunch {
    /** A first run: the app's own flag is still set, so setup has never been presented. */
    data object FirstRun : SetupLaunch

    /** A setup this install began and never finished: resume at the step it stopped on. */
    data class Resume(val step: SetupStep) : SetupLaunch

    /** Nothing to do: setup is finished, or this install never started one. */
    data object None : SetupLaunch

    companion object {
        /**
         * Called when the flow is presented. One stored fact — the step it is on — records that
         * this install has begun setup, so a kill before the first step change resumes instead of
         * skipping.
         */
        fun onPresent(settings: Settings): SetupLaunch {
            SetupFlowModel(settings).recordStarted()
            return decision(settings, firstRunRequested = false)
        }

        fun decision(settings: Settings, firstRunRequested: Boolean): SetupLaunch {
            val flow = SetupFlowModel(settings)
            if (flow.isDone) return None

            if (firstRunRequested) return FirstRun

            // Upgraded installs have never written a setup key; they must not be sent into setup.
            if (!flow.hasStarted) return None
            return Resume(flow.step)
        }
    }
}
