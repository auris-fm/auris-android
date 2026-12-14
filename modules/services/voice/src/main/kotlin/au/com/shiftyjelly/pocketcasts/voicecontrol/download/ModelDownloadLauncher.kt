package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The single call site the Application makes at startup (Onboarding: the download "starts
 * at first launch"). Owns the persisted started-flag so "first launch" survives process
 * restarts: the first launch schedules, every later launch is a no-op.
 */
@Singleton
class ModelDownloadLauncher @Inject constructor(
    @ApplicationContext context: Context,
    private val controller: ModelDownloadController,
) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun onAppStarted() {
        if (prefs.getBoolean(KEY_STARTED, false)) {
            controller.startIfFirstLaunch(firstLaunch = false)
        } else {
            prefs.edit().putBoolean(KEY_STARTED, true).apply()
            controller.startIfFirstLaunch(firstLaunch = true)
        }
    }

    companion object {
        private const val PREFS = "onboarding_model_download"
        private const val KEY_STARTED = "started"
    }
}
