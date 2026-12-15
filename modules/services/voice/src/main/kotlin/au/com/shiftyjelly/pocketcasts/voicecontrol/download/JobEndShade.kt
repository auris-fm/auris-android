package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import android.app.Notification
import android.app.NotificationManager
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState

/**
 * What ending the download job does to the shade: stop the progress relay, then
 * settle the notification — a RESCHEDULED run keeps a line (the failure or
 * free-space refusal, posted here synchronously: the relay could race its own
 * cancellation and lose the failure line), a SUCCESSFUL run removes the
 * progress notification. Finally the job itself ends.
 */
internal object JobEndShade {
    fun finish(
        manager: NotificationManager,
        relay: DownloadProgressNotificationRelay?,
        state: ModelDownloadState,
        notificationFor: (ModelDownloadState) -> Notification?,
        reschedule: Boolean,
        postId: Int,
        onCancel: () -> Unit,
        jobFinished: (Boolean) -> Unit,
    ) {
        relay?.stop()
        if (reschedule) {
            notificationFor(state)?.let {
                manager.notify(postId, it)
            }
        } else {
            manager.cancel(postId)
            onCancel()
        }
        jobFinished(reschedule)
    }
}
