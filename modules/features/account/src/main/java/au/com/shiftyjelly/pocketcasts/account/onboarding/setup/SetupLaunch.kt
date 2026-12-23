package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupStep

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
         * Called when the flow is presented: decides whether it opens ([decision]) and, when it
         * does, records that this install has begun setup — the step it is on — so a kill before
         * the first step change resumes instead of skipping. An install that does not open setup
         * (an upgraded install, or a finished setup) writes nothing.
         */
        fun onPresent(settings: Settings, firstRunRequested: Boolean): SetupLaunch {
            val launch = decision(settings, firstRunRequested)
            if (launch != None) SetupFlowModel(settings).recordStarted()
            return launch
        }

        /**
         * Whether a launch starts onboarding at all: signed out, no pairing link, and setup is
         * due — a first run, or a setup this install began and never finished. The onboarding
         * gate calls this instead of keeping a second rule about when setup opens.
         */
        fun shouldOpen(settings: Settings, isLoggedIn: Boolean, isPairingDeepLink: Boolean): Boolean = !isLoggedIn &&
            !isPairingDeepLink &&
            decision(settings, firstRunRequested = !settings.hasCompletedOnboarding()) != None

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
