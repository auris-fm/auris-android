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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Offers the guided first try by notification when the models finish while the
 * app is in the background (spec onboarding.md, guided first try). The offer is
 * spent by this notification and by the in-app surfaces alike
 * ([Settings.onboardingGuidedTryOffered]); without notification permission the
 * notification is skipped so the next open offers in the app.
 */
@Singleton
class GuidedTryStartup @Inject constructor(
    private val modelDownloadController: ModelDownloadController,
    private val foregroundStateMonitor: ForegroundStateMonitor,
    private val voiceLanguageSupport: VoiceLanguageSupport,
    private val guidedTryObserver: GuidedTryObserver,
    private val playbackManager: au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackManager,
    private val settings: Settings,
    @ApplicationContext private val context: Context,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Starts watching for a background finish. Called once from the Application. */
    fun start() {
        // Player-state facts for the sheet's arm windows: only state arriving
        // while a command's sink call is in flight can confirm a line.
        scope.launch {
            playbackManager.playbackStateFlow.collect { state ->
                guidedTryObserver.onPlaybackState(isPlaying = state.isPlaying, positionMs = state.positionMs)
            }
        }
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
                    // hasCompletedOnboarding() alone: the intro step is also
                    // blank on a fresh install before the intro saves its first
                    // step, which would count a fresh install as finished.
                    introFinished = settings.hasCompletedOnboarding(),
                    micGranted = micGranted(),
                    notificationPermission = NotificationManagerCompat.from(context).areNotificationsEnabled(),
                    offeredBefore = settings.onboardingGuidedTryOffered.value,
                    languageSupported = voiceLanguageSupport.isSupported(),
                )
                if (notify) {
                    if (!canPostNotifications()) {
                        // Denied permission is visible, not swallowed: the
                        // offer stays unspent, so the next open offers in the
                        // app (the spec's no-permission path).
                        Timber.w("Guided-try notification skipped: notification permission not granted")
                        return@collect
                    }
                    // Spend the offer BEFORE posting, so a re-emitted Ready (a
                    // re-verification, a second collector) cannot notify twice.
                    settings.onboardingGuidedTryOffered.set(true, updateModifiedAt = false)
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
        // The tap opens the guided try in the app's own task: NEW_TASK only,
        // no clear flags. A running task (player, podcast page) comes forward
        // with the try on top of it; if the process was dead the try is the
        // task's root and starts MainActivity when it finishes.
        val openIntent = Intent(GuidedTryStartup.ACTION_OPEN_GUIDED_TRY)
            .setClassName(context, "au.com.shiftyjelly.pocketcasts.ui.GuidedTryActivity")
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

        /** The action the guided-try activity is launched with. */
        const val ACTION_OPEN_GUIDED_TRY = "fm.auris.action.OPEN_GUIDED_TRY"
    }
}

/** Whether a notification may be posted right now: the runtime permission.
 *  The app's minSdk is 35, so POST_NOTIFICATIONS always exists — there is no
 *  below-33 case where the check would wrongly report denied. */
internal fun canPostNotifications(context: Context): Boolean = context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
    android.content.pm.PackageManager.PERMISSION_GRANTED
