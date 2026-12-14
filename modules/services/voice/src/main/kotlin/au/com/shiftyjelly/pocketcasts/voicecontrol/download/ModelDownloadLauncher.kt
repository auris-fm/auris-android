package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import javax.inject.Inject
import javax.inject.Singleton

/**
 * The call sites the Application and its process lifecycle make (Onboarding: the download
 * "starts at first launch"): process start derives the state from disk, the first
 * foreground schedules the user-initiated job (it can only be scheduled while visible).
 */
@Singleton
class ModelDownloadLauncher @Inject constructor(
    private val controller: ModelDownloadController,
) {
    /** Process start: derive the state from disk; the schedule waits for the foreground
     *  (a user-initiated job can only be scheduled while the app is visible). */
    fun onAppStarted() {
        controller.startIfFirstLaunch(firstLaunch = true)
    }

    /** Called on ProcessLifecycleOwner ON_START: the first visible moment schedules the
     *  download; a refused schedule is caught and retried here next time. */
    fun onAppForegrounded() {
        controller.onAppForegrounded()
    }
}
