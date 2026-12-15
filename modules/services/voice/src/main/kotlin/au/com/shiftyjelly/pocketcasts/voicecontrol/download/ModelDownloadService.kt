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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var progressRelay: DownloadProgressNotificationRelay? = null
    private lateinit var notificationManager: NotificationManager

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
        progressRelay = DownloadProgressNotificationRelay(
            scope = scope,
            state = controller.state,
            notificationFor = notifications::notificationFor,
            post = { notificationManager.notify(NOTIFICATION_ID, it) },
        ).also { it.start() }
        scope.launch {
            try {
                val backend = asrBackendSelector.select()
                if (backend == null) {
                    // Unsupported language: nothing to download (the spec's launch rule).
                    finish(notificationManager, params, reschedule = false)
                    return@launch
                }
                // The ASR model set first, then the LFM router model, then the translation
                // model (where the language uses one); each file resumes where it stopped and
                // its progress flows through [modelManager.downloadState].
                val asrResult = modelManager.ensureModel(backend.requiredModel)
                if (asrResult.isFailure) {
                    controller.onFailed(asrResult.exceptionOrNull()?.message ?: "download failed")
                    finish(notificationManager, params, reschedule = true) // exponential backoff reruns the job
                    return@launch
                }
                val lfm = modelManager.ensureLfmModel()
                if (lfm.isFailure) {
                    controller.onFailed(lfm.exceptionOrNull()?.message ?: "LFM download failed")
                    finish(notificationManager, params, true)
                    return@launch
                }
                val warm = TranslationModelWarmup.warm(
                    translationStage,
                    sourceLanguage = java.util.Locale.getDefault().language,
                )
                if (warm.isFailure) {
                    controller.onFailed(warm.exceptionOrNull()?.message ?: "translation model failed")
                    finish(notificationManager, params, true)
                    return@launch
                }
                // Ready only after every file is verified — the state the app may show, and
                // the one that removes the progress notification.
                controller.onVerifiedReady()
                finish(notificationManager, params, false)
            } catch (t: Throwable) {
                controller.onFailed(t.message ?: t.javaClass.simpleName)
                finish(notificationManager, params, true)
            }
        }
        return true // work continues off the main thread
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        // Stop requested (e.g. constraints changed): reschedule, the download must survive.
        JobEndShade.stopped(
            manager = notificationManager,
            relay = progressRelay,
            postId = NOTIFICATION_ID,
        )
        scope.cancel()
        return true
    }

    private fun finish(
        notificationManager: NotificationManager,
        params: JobParameters?,
        reschedule: Boolean,
    ) {
        JobEndShade.finish(
            manager = notificationManager,
            relay = progressRelay,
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
