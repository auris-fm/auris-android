package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import android.app.Notification
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow

/**
 * Reposts the download-set notification on every state change for as long as
 * the job runs. The service stops it when the job finishes (and on stop) —
 * a relay outliving its job leaked the service and resurrected notification
 * 4243 after every finished run.
 */
class DownloadProgressNotificationRelay(
    private val scope: CoroutineScope,
    private val state: StateFlow<ModelDownloadState>,
    private val notificationFor: (ModelDownloadState) -> Notification?,
    private val post: (Notification) -> Unit,
) {
    private var job: Job? = null

    fun start() {
        job = scope.launch {
            state.collect { s ->
                notificationFor(s)?.let(post)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }
}
