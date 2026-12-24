package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.voicecontrol.foreground.ForegroundStateMonitor
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Notifies that voice is ready when the models finish while the app is in the
 * background (spec onboarding.md, guided first try): the notification only
 * says voice is ready and opens the app — it NEVER spends the guided-try
 * offer, and the sheet comes only at the next playback start over the player.
 * Posts at most once per process; without notification permission nothing
 * posts, and the try is offered in the app at the next qualifying start.
 */
@Singleton
class GuidedTryStartup @Inject constructor(
    private val modelDownloadController: ModelDownloadController,
    private val foregroundStateMonitor: ForegroundStateMonitor,
    private val voiceLanguageSupport: VoiceLanguageSupport,
    private val guidedTryObserver: GuidedTryObserver,
    private val settings: Settings,
    @ApplicationContext private val context: Context,
    // Injected so tests can drive the collector on a test dispatcher instead
    // of waiting on the wall clock.
    @javax.inject.Named("guidedTryStartup")
    private val dispatcher: CoroutineDispatcher,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    /** Starts watching for a background finish. Called once from the Application. */
    fun start() {
        scope.launch {
            // The CONTROLLER's state: verified Ready, which includes the
            // translation model the service warms after the per-file manager
            // state already reads Ready. Watching the manager
            // state notified and spent the offer while voice was still blocked.
            modelDownloadController.state.combine(foregroundStateMonitor.isInForeground) { state, foreground ->
                state to foreground
            }.collect { (state, foreground) ->
                if (state !is ModelDownloadState.Ready) return@collect
                val notify = GuidedTryFinishNotification.shouldNotify(
                    inForeground = foreground,
                    // Setup isn't finished until onboarding has completed; a
                    // fresh install has not, whatever else is ready.
                    introFinished = settings.hasCompletedOnboarding(),
                    micGranted = micGranted(),
                    notificationPermission = NotificationManagerCompat.from(context).areNotificationsEnabled(),
                    notifiedBefore = settings.onboardingGuidedTryVoiceReadyNotified.value,
                    languageSupported = voiceLanguageSupport.isSupported(),
                )
                if (notify) {
                    if (!canPostNotifications()) {
                        // Denied permission is visible, not swallowed: nothing
                        // posts, and the next qualifying playback start still
                        // offers in the app (the spec's no-permission path).
                        Timber.w("Guided-try notification skipped: notification permission not granted")
                        return@collect
                    }
                    // Mark posted BEFORE posting, so a re-emitted Ready (a
                    // re-verification, a second collector) — or a later process
                    // — cannot post twice. Persisted, because onboarding.md
                    // says the notification posts ONCE, not once per process.
                    // The OFFER is not touched: spending it is the playback
                    // start's job, when the sheet is actually shown.
                    settings.onboardingGuidedTryVoiceReadyNotified.set(true, updateModifiedAt = false)
                    postNotification()
                }
            }
        }
    }

    private fun micGranted(): Boolean = context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
        android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun postNotification() {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            // The channel reads in system settings; it names the feature, not
            // the try.
            NotificationChannel(CHANNEL_ID, context.getString(au.com.shiftyjelly.pocketcasts.localization.R.string.onboarding_voice_channel), NotificationManager.IMPORTANCE_DEFAULT),
        )
        // The tap opens the APP, not the try: it only says voice is ready
        // (spec onboarding.md l73), and the sheet comes the next time playback
        // starts over the player. NEW_TASK only, no clear flags: a running
        // task (player, podcast page) comes forward where it was.
        val openIntent = Intent(Intent.ACTION_MAIN)
            .setClassName(context, "au.com.shiftyjelly.pocketcasts.ui.MainActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val open = PendingIntent.getActivity(
            context,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(au.com.shiftyjelly.pocketcasts.images.R.drawable.notification)
            .setContentTitle(context.getString(au.com.shiftyjelly.pocketcasts.localization.R.string.onboarding_guided_try_title))
            .setContentText(context.getString(au.com.shiftyjelly.pocketcasts.localization.R.string.onboarding_guided_try_instruction))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            // The gate above makes this rare (a revocation between check and
            // post); it must not crash the watcher.
            Timber.w(e, "Guided-try notification revoked mid-post")
        }
    }

    private fun canPostNotifications(): Boolean = canPostNotifications(context)

    companion object {
        private const val CHANNEL_ID = "auris_guided_try"
        private const val NOTIFICATION_ID = 4210
    }
}

/** Whether a notification may be posted right now: the runtime permission.
 *  The app's minSdk is 35, so POST_NOTIFICATIONS always exists — there is no
 *  below-33 case where the check would wrongly report denied. */
internal fun canPostNotifications(context: Context): Boolean = context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
    android.content.pm.PackageManager.PERMISSION_GRANTED
