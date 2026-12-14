package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Context
import android.os.Build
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
 * The platform job behind [ModelDownloadController]: a user-initiated data-transfer job on
 * Android 14+ and a dataSync foreground service below (declared in the manifest per API
 * level). It runs OUTSIDE VoiceControlService — the download never waits for the microphone
 * permission and never starts or stops with listening. The OS owns backgrounding and process
 * restarts ([JobInfo] exponential backoff reschedules a failed run); per-file resume with
 * backoff lives in [ModelManager]. The progress notification is required below Android 14
 * and kept uniform above: "Getting voice ready · N%", gone when verification says ready.
 */
@AndroidEntryPoint
class ModelDownloadService : JobService() {

    @Inject lateinit var modelManager: ModelManager
    @Inject lateinit var asrBackendSelector: AsrBackendSelector
    @Inject lateinit var controller: ModelDownloadController
    @Inject lateinit var notifications: ModelDownloadNotifications
    @Inject lateinit var translationStage: au.com.shiftyjelly.pocketcasts.voicecontrol.asr.TranslationStage

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        notifications.ensureChannel()
    }

    override fun onStartJob(params: JobParameters?): Boolean {
        // Below Android 14 the job runs as a dataSync foreground service and MUST show a
        // notification within the platform's start window.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val initial = notifications.notificationFor(controller.state.value)
                ?: notifications.notificationFor(
                    ModelDownloadState.Downloading(progressPercent = 0),
                )!!
            startForeground(NOTIFICATION_ID, initial)
        }
        scope.launch {
            try {
                val backend = asrBackendSelector.select()
                if (backend == null) {
                    // Unsupported language: nothing to download (the spec's launch rule).
                    finish(params, reschedule = false)
                    return@launch
                }
                // The ASR model set first, then the LFM router model; each file resumes
                // where it stopped. ModelManager publishes per-file progress through the
                // shared download state.
                val asrResult = modelManager.ensureModel(backend.requiredModel)
                if (asrResult.isFailure) {
                    controller.onFailed(asrResult.exceptionOrNull()?.message ?: "download failed")
                    finish(params, reschedule = true) // exponential backoff reruns the job
                    return@launch
                }
                val lfm = modelManager.ensureLfmModel()
                if (lfm.isFailure) {
                    controller.onFailed(lfm.exceptionOrNull()?.message ?: "LFM download failed")
                    finish(params, true)
                    return@launch
                }
                // The translation model downloads quietly with the others (Onboarding); a
                // failure here leaves Ready unreported and reschedules.
                val warm = TranslationModelWarmup.warm(
                    translationStage,
                    sourceLanguage = java.util.Locale.getDefault().language,
                )
                if (warm.isFailure) {
                    controller.onFailed(warm.exceptionOrNull()?.message ?: "translation model failed")
                    finish(params, true)
                    return@launch
                }
                // Ready only after every file is verified — the state the app may show,
                // and the one that cancels the progress notification.
                controller.onVerifiedReady()
                finish(params, false)
            } catch (t: Throwable) {
                controller.onFailed(t.message ?: t.javaClass.simpleName)
                finish(params, true)
            }
        }
        return true // work continues off the main thread
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        // Stop requested (e.g. constraints changed): reschedule, the download must survive.
        scope.cancel()
        return true
    }

    private fun finish(params: JobParameters?, reschedule: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !reschedule) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        jobFinished(params, reschedule)
    }

    companion object {
        const val NOTIFICATION_ID = 4_243
    }
}
