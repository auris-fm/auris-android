package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob

/**
 * Bookkeeping for the download job's runs. Each [start] creates a fresh scope,
 * progress relay, and stop flag — the system can deliver a rescheduled job to
 * a still-bound service instance, so a previous run's cancelled scope and set
 * flag must never bleed into the next run (the job would hang until the
 * system timed it out).
 */
internal class JobRuns {
    class Run internal constructor(
        val scope: CoroutineScope,
        val relay: DownloadProgressNotificationRelay,
        val stopped: AtomicBoolean,
    )

    private var current: Run? = null

    /** A fresh run: live scope, clear flag; it becomes the current run. */
    fun start(relayFactory: (CoroutineScope) -> DownloadProgressNotificationRelay): Run {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val r = Run(scope, relayFactory(scope), AtomicBoolean(false))
        current = r
        return r
    }

    /** Stops the current run only: sets its flag, cancels its scope, and
     *  returns it (or null when no run is active) for the caller's cleanup. */
    fun stopCurrent(): Run? {
        val r = current ?: return null
        r.stopped.set(true)
        r.scope.coroutineContext[Job]?.cancel()
        return r
    }
}
