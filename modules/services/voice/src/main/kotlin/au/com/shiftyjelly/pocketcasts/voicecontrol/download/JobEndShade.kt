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
        jobFinished: (Boolean) -> Unit,
    ) {
        relay?.stop()
        if (reschedule) {
            notificationFor(state)?.let {
                manager.notify(postId, it)
            }
        } else {
            manager.cancel(postId)
        }
        jobFinished(reschedule)
    }

    /**
     * The system stopped the job (constraints changed, the user stopped it):
     * cancel the progress notification — with DETACH the system no longer
     * removes it, and a stuck ongoing line nothing updates is worse than an
     * empty shade. The rescheduled run posts progress again when it starts.
     */
    fun stopped(
        manager: NotificationManager,
        relay: DownloadProgressNotificationRelay?,
        postId: Int,
    ) {
        relay?.stop()
        manager.cancel(postId)
    }
}
