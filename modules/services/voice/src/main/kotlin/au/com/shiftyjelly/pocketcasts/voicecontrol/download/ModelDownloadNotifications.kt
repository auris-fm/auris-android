package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The download's progress notification (Onboarding: the download "shows whatever progress
 * notification the platform requires for a long download"): quiet and ongoing while the
 * models download, cancelled when verification says ready, the free-space refusal while
 * there is not enough room, and the failure line once repeated retries gave up.
 */
@Singleton
class ModelDownloadNotifications @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    fun ensureChannel() {
        val nm = notificationManager()
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(au.com.shiftyjelly.pocketcasts.localization.R.string.onboarding_voice_getting_ready),
            NotificationManager.IMPORTANCE_LOW,
        )
        channel.setSound(null, null)
        nm.createNotificationChannel(channel)
    }

    /** The notification for [state], or `null` when nothing should show (verified-ready). */
    fun notificationFor(state: ModelDownloadState): Notification? = when (state) {
        ModelDownloadState.Ready -> null
        is ModelDownloadState.Downloading -> base(state.progressPercent)
            .setProgress(100, state.progressPercent, state.progressPercent <= 0)
            .setContentText(
                context.getString(
                    au.com.shiftyjelly.pocketcasts.localization.R.string.onboarding_voice_getting_ready_progress,
                    state.progressPercent,
                ),
            )
            .build()
        is ModelDownloadState.NeedsFreeSpace -> base(0, ongoing = false)
            .setContentText(
                context.getString(
                    au.com.shiftyjelly.pocketcasts.localization.R.string.onboarding_voice_needs_free_space,
                    formatBytes(state.requiredBytes),
                ),
            )
            .build()
        is ModelDownloadState.Failed -> base(0, ongoing = false)
            .setContentText(
                context.getString(au.com.shiftyjelly.pocketcasts.localization.R.string.onboarding_voice_download_failed),
            )
            .build()
        ModelDownloadState.NotStarted -> null
    }

    private fun base(progress: Int, ongoing: Boolean = true): NotificationCompat.Builder =
        NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setContentTitle(
                context.getString(au.com.shiftyjelly.pocketcasts.localization.R.string.onboarding_voice_getting_ready),
            )
            .setContentIntent(contentIntent())
            .setProgress(100, progress, progress <= 0)

    private fun contentIntent(): PendingIntent? = PendingIntent.getActivity(
        context,
        0,
        context.packageManager.getLaunchIntentForPackage(context.packageName),
        PendingIntent.FLAG_IMMUTABLE,
    )

    private fun notificationManager(): NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    companion object {
        const val CHANNEL_ID = "onboarding_model_download"

        /** Human size for "Needs <size> free space": MB below a gigabyte, GB at or above. */
        fun formatBytes(bytes: Long): String =
            if (bytes >= 1_000_000_000) {
                String.format(Locale.getDefault(), "%.1f GB", bytes / 1_000_000_000.0)
            } else {
                String.format(Locale.getDefault(), "%d MB", bytes / 1_000_000)
            }
    }
}
