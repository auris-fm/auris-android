package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import android.app.NotificationManager
import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Context
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackendSelector
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelManager
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The USER-INITIATED data-transfer job behind [ModelDownloadController] (minSdk 35, so no
 * pre-14 branch exists). It runs OUTSIDE VoiceControlService — the download never waits for
 * the microphone permission and never starts or stops with listening. The OS owns
 * backgrounding and process restarts (exponential backoff reschedules a failed run);
 * per-file resume lives in [ModelManager].
 *
 * While the job runs, its progress notification is shown and kept current from the
 * downloader's per-file progress; it is removed when verification reports ready, and reworded
 * to the free-space refusal or the failure line in those states.
 */
@AndroidEntryPoint
class ModelDownloadService : JobService() {

    @Inject lateinit var modelManager: ModelManager
    @Inject lateinit var asrBackendSelector: AsrBackendSelector
    @Inject lateinit var controller: ModelDownloadController
    @Inject lateinit var notifications: ModelDownloadNotifications
    @Inject lateinit var translationStage: au.com.shiftyjelly.pocketcasts.voicecontrol.asr.TranslationStage

    private lateinit var notificationManager: NotificationManager

    /**
     * Everything belonging to the CURRENT job run, created fresh in [onStartJob]:
     * JobScheduler can deliver a rescheduled job to a still-bound service
     * instance, so the run's scope and stop flag must be per run — a previous
     * run's cancelled scope and set flag must never leave the new run hanging
     * or silent.
     */
    private var run: Run? = null

    private class Run(
        val scope: CoroutineScope,
        val relay: DownloadProgressNotificationRelay,
        val stopped: java.util.concurrent.atomic.AtomicBoolean,
    )

    override fun onCreate() {
        super.onCreate()
        notifications.ensureChannel()
    }

    override fun onStartJob(params: JobParameters?): Boolean {
        notificationManager =
            getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // A user-initiated job must register its notification on the JOB within seconds of
        // starting, or the system stops it; progress updates then go to the same ID.
        val startNotification = notifications.notificationFor(controller.state.value)
            ?: notifications.notificationFor(ModelDownloadState.Downloading(progressPercent = 0))!!
        // Hand the job's set total to the controller and mark the state Downloading: on the
        // resume path no schedule ran in this process (round 4, device evidence).
        controller.onJobStarted(params?.extras?.getLong(ModelDownloadController.KEY_REQUIRED_BYTES) ?: 0L)
        setNotification(requireNotNull(params), NOTIFICATION_ID, startNotification, JOB_END_NOTIFICATION_POLICY_DETACH)
        notificationManager.notify(NOTIFICATION_ID, startNotification)
        // Keep the notification moving with the OVERALL percent: the
        // per-file state restarts at 0 for each file; the controller's state is the
        // byte-weighted whole-set line the user should see. The relay is stopped
        // when the job finishes, so a finished run cannot keep reposting.
        val runScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val runStopped = java.util.concurrent.atomic.AtomicBoolean(false)
        val relay = DownloadProgressNotificationRelay(
            scope = runScope,
            state = controller.state,
            notificationFor = notifications::notificationFor,
            post = { notificationManager.notify(NOTIFICATION_ID, it) },
        ).also { it.start() }
        val work = DownloadJobWork<au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackend> { runStopped.get() }
        run = Run(runScope, relay, runStopped)
        runScope.launch {
            work.run(
                selectBackend = asrBackendSelector::select,
                ensureAsr = { modelManager.ensureModel(it.requiredModel) },
                ensureLfm = modelManager::ensureLfmModel,
                warmTranslation = {
                    TranslationModelWarmup.warm(
                        translationStage,
                        sourceLanguage = java.util.Locale.getDefault().language,
                    )
                },
                onReady = controller::onVerifiedReady,
                onFailed = controller::onFailed,
                finish = { reschedule -> finish(notificationManager, relay, params, reschedule) },
            )
        }
        return true // work continues off the main thread
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        // Stop requested (e.g. constraints changed): reschedule, the download must survive.
        // The in-flight work run must neither report failure nor finish: a stop is not a
        // failure, the shade stays empty, and the rescheduled run redoes the work. Only
        // THIS run's scope and flag are touched — the rescheduled run gets fresh ones.
        val current = run
        if (current != null) {
            current.stopped.set(true)
            JobEndShade.stopped(
                manager = notificationManager,
                relay = current.relay,
                postId = NOTIFICATION_ID,
            )
            current.scope.cancel()
        }
        return true
    }

    private fun finish(
        notificationManager: NotificationManager,
        relay: DownloadProgressNotificationRelay,
        params: JobParameters?,
        reschedule: Boolean,
    ) {
        JobEndShade.finish(
            manager = notificationManager,
            relay = relay,
            state = controller.state.value,
            notificationFor = notifications::notificationFor,
            reschedule = reschedule,
            postId = NOTIFICATION_ID,
            jobFinished = { jobFinished(params, it) },
        )
    }

    companion object {
        const val NOTIFICATION_ID = 4_243
    }
}
