package au.com.shiftyjelly.pocketcasts.repositories.sync

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.repositories.notification.NotificationOpenReceiverActivity
import au.com.shiftyjelly.pocketcasts.utils.AppPlatform
import au.com.shiftyjelly.pocketcasts.utils.Util
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import au.com.shiftyjelly.pocketcasts.images.R as IR
import au.com.shiftyjelly.pocketcasts.localization.R as LR

/**
 * The once-cap of the hold's background notification: at most ONE per hold episode
 * (docs/specs/accounts.md, After "Not now"), until the user opens the notice or agrees. The
 * flag lives in the gate's own prefs file, because the hold it describes survives restarts.
 */
class TermsHoldNotificationPolicy(private val prefs: SharedPreferences) {
    fun shouldPost(): Boolean = !posted

    fun onPosted() {
        prefs.edit().putBoolean(KEY_POSTED, true).apply()
    }

    /** The notice was opened (foreground dialog or the notification's tap): a new hold may post again. */
    fun onNoticeOpened() {
        prefs.edit().putBoolean(KEY_POSTED, false).apply()
    }

    private val posted: Boolean
        get() = prefs.getBoolean(KEY_POSTED, false)

    companion object {
        /** Shared with [TermsAcceptanceGate], which clears the cap when the hold ends. */
        const val PREFS_NAME = "TermsAcceptance"
        private const val KEY_POSTED = "terms_hold_notification_posted"
    }
}

/**
 * The updated-terms hold's ONE background notification (docs/specs/accounts.md, After "Not
 * now"): when a held action happens while the app is in the background, the app posts at most
 * one notification that opens the notice, until the user opens the notice or agrees. With
 * notification permission off it posts none — the Settings row and the next-launch notice
 * still lead back.
 */
class TermsHoldNotification @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val policy = TermsHoldNotificationPolicy(context.getSharedPreferences(TermsHoldNotificationPolicy.PREFS_NAME, Context.MODE_PRIVATE))

    fun show(openNoticeIntent: Intent) {
        if (!policy.shouldPost()) return
        if (ActivityCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        val pendingIntent = if (Util.getAppPlatform(context) == AppPlatform.Phone) {
            PendingIntent.getActivity(context, 0, NotificationOpenReceiverActivity.toDeeplinkIntentRelay(context, openNoticeIntent), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        } else {
            PendingIntent.getActivity(context, 0, openNoticeIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        val notification = NotificationCompat.Builder(context, Settings.NotificationChannel.NOTIFICATION_CHANNEL_ID_TERMS_HOLD.id)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentTitle(context.getString(LR.string.terms_hold_notification_title))
            .setContentText(context.getString(LR.string.terms_hold_notification_text))
            .setAutoCancel(true)
            .setSmallIcon(IR.drawable.ic_failedwarning)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingIntent)
            .build()
        NotificationManagerCompat.from(context).notify(Settings.NotificationId.TERMS_HOLD.value, notification)
        policy.onPosted()
    }

    fun onNoticeOpened() = policy.onNoticeOpened()
}

/** The [Intent] extra that makes [MainActivity] open the updated-terms notice. */
const val EXTRA_OPEN_TERMS_NOTICE = "au.com.shiftyjelly.pocketcasts.OPEN_TERMS_NOTICE"
