package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import android.app.job.JobParameters
import android.app.job.JobService
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackendSelector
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
 * restarts; per-file resume with backoff lives in [ModelManager].
 */
@AndroidEntryPoint
class ModelDownloadService : JobService() {

    @Inject lateinit var modelManager: ModelManager
    @Inject lateinit var asrBackendSelector: AsrBackendSelector
    @Inject lateinit var controller: ModelDownloadController

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartJob(params: JobParameters?): Boolean {
        scope.launch {
            try {
                val backend = asrBackendSelector.select()
                if (backend == null) {
                    // Unsupported language: nothing to download (the spec's launch rule).
                    jobFinished(params, false)
                    return@launch
                }
                // The ASR model set first, then the LFM router model; each file resumes
                // where it stopped.
                val asrResult = modelManager.ensureModel(backend.requiredModel)
                if (asrResult.isFailure) {
                    controller.onFailed(asrResult.exceptionOrNull()?.message ?: "download failed")
                    jobFinished(params, /* wantsReschedule = */ true)
                    return@launch
                }
                val lfm = modelManager.ensureLfmModel()
                if (lfm.isFailure) {
                    controller.onFailed(lfm.exceptionOrNull()?.message ?: "LFM download failed")
                    jobFinished(params, true)
                    return@launch
                }
                // Ready only after every file is verified — the state the app may show.
                controller.onVerifiedReady()
                jobFinished(params, false)
            } catch (t: Throwable) {
                controller.onFailed(t.message ?: t.javaClass.simpleName)
                jobFinished(params, true)
            }
        }
        return true // work continues off the main thread
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        // Stop requested (e.g. job replaced): reschedule, the download must survive.
        scope.cancel()
        return true
    }
}
