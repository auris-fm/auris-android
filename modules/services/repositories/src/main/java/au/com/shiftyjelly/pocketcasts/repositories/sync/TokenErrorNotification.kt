package au.com.shiftyjelly.pocketcasts.repositories.sync

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.repositories.notification.NotificationOpenReceiverActivity
import au.com.shiftyjelly.pocketcasts.utils.AppPlatform
import au.com.shiftyjelly.pocketcasts.utils.Util
import com.automattic.eventhorizon.EventHorizon
import com.automattic.eventhorizon.SignedOutAlertShownEvent
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import au.com.shiftyjelly.pocketcasts.images.R as IR
import au.com.shiftyjelly.pocketcasts.localization.R as LR

open class TokenErrorNotification @Inject constructor(
    private val eventHorizon: EventHorizon,
    @ApplicationContext private val context: Context,
) {

    private var lastSignInErrorNotification: Long? = null

    /**
     * Asks the user to sign in again when there is no intent to relay (the stored credential can
     * no longer be read): opens the sign-in entry point through [NotificationOpenReceiverActivity].
     */
    fun showSignInError() {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
        show(launch)
    }

    fun show(intent: Intent) {
        if (Util.isTv(context)) {
            return
        }
        onShowSignInErrorNotificationDebounced {
            eventHorizon.track(SignedOutAlertShownEvent)
        }

        if (ActivityCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            val pendingIntent = if (Util.getAppPlatform(context) == AppPlatform.Phone) {
                PendingIntent.getActivity(context, 0, NotificationOpenReceiverActivity.toDeeplinkIntentRelay(context, intent), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            } else {
                PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            }
            val notification = NotificationCompat.Builder(context, Settings.NotificationChannel.NOTIFICATION_CHANNEL_ID_SIGN_IN_ERROR.id)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setContentTitle(context.getString(LR.string.token_refresh_sign_in_error_title))
                .setContentText(context.getString(LR.string.token_refresh_sign_in_error_description))
                .setAutoCancel(true)
                .setSmallIcon(IR.drawable.ic_failedwarning)
                .setOnlyAlertOnce(true)
                .setContentIntent(pendingIntent)
                .build()
            NotificationManagerCompat.from(context).notify(Settings.NotificationId.SIGN_IN_ERROR.value, notification)
        }
    }

    // Avoid invoking the passed function multiple times in a short period of time
    @Synchronized
    private fun onShowSignInErrorNotificationDebounced(onTokenErrorUiShown: () -> Unit) {
        val now = System.currentTimeMillis()
        // Do not invoke this method more than once every 2 seconds
        val shouldInvoke = lastSignInErrorNotification == null ||
            lastSignInErrorNotification!! < now - (2 * 1000)
        if (shouldInvoke) {
            onTokenErrorUiShown()
        }
        lastSignInErrorNotification = now
    }
}
