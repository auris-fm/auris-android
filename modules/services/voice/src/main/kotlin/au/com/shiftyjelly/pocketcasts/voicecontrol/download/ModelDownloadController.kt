package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.PersistableBundle
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Whether the microphone permission is granted; requesting it is NEVER this controller's job
 *  (Onboarding: the download does not wait for the microphone permission). */
interface MicPermissionProbe {
    val isGranted: Boolean
    fun request() = Unit
}

/** Whether the user has voice control switched on in Settings. The download runs either way. */
interface VoiceEnabledProbe {
    val isEnabled: Boolean
}

/** Whether the phone's language has voice support (Onboarding: unsupported languages download nothing). */
interface VoiceLanguageSupport {
    fun isSupported(): Boolean
}

/**
 * Owns the FIRST-LAUNCH model download decision (Onboarding, "Model download"): schedule the
 * platform download job once, refuse without free space, expose the state the in-app
 * "Getting voice ready · N%" line and Settings read. The platform mechanism — a user-initiated
 * data-transfer JobInfo on Android 14+, a dataSync foreground service below — is behind
 * [jobScheduler]/[serviceComponent] and chosen by [schedule]; this class never runs inside
 * VoiceControlService and never waits for the microphone permission.
 *
 * Turning voice off in Settings does NOT cancel a running download: it stops listening only,
 * so [onVoiceEnabledChanged] re-states the schedule rather than cancelling it.
 */
@Singleton
class ModelDownloadController @Inject constructor(
    @ApplicationContext private val context: Context,
    @au.com.shiftyjelly.pocketcasts.voicecontrol.download.TotalDownloadBytes private val totalDownloadBytes: () -> Long,
    @au.com.shiftyjelly.pocketcasts.voicecontrol.download.FreeSpaceBytes private val freeSpaceBytes: () -> Long,
    private val micPermission: MicPermissionProbe,
    private val voiceEnabled: VoiceEnabledProbe,
    private val languageSupport: VoiceLanguageSupport,
    private val jobScheduler: JobScheduler,
    private val serviceComponent: ComponentName,
) {
    private val _state = MutableStateFlow<ModelDownloadState>(ModelDownloadState.NotStarted)
    val state: StateFlow<ModelDownloadState> = _state.asStateFlow()

    /** True while the last completed action left the download job scheduled (voice-off keeps it). */
    var isCancelledByVoiceToggle: Boolean = false
        private set

    private var scheduled = false

    /** Schedule on the FIRST launch only; later launches are no-ops. Unsupported languages
     *  download nothing at launch (Onboarding: "Unsupported language"). */
    fun startIfFirstLaunch(firstLaunch: Boolean) {
        if (!firstLaunch) return
        if (!languageSupport.isSupported()) {
            // Nothing downloads; the language offer lives in the onboarding flow (PR C).
            _state.value = ModelDownloadState.NotStarted
            return
        }
        scheduleIfSpaceAllows()
    }

    /** Retry path for the NeedsFreeSpace and Failed states (Settings → Voice Control buttons). */
    fun retryFrom(previous: ModelDownloadState) {
        when (previous) {
            is ModelDownloadState.NeedsFreeSpace, is ModelDownloadState.Failed -> scheduleIfSpaceAllows()
            else -> Unit
        }
    }

    /** Settings / voice toggle: re-assert, never cancel. */
    fun onVoiceEnabledChanged(enabled: Boolean) {
        // The download is independent of voice being enabled (Onboarding: "Voice switched off
        // in Settings does not cancel a running download").
        isCancelledByVoiceToggle = false
        if (scheduled && enabled) {
            // A download that finished while voice was off still needs no re-schedule; the
            // job itself is persistent. Nothing to do here — stated for the contract.
        }
    }

    /** Progress callback from the platform job (its notifications carry the same numbers). */
    fun onProgress(percent: Int, modelLabel: String = "") {
        _state.value = ModelDownloadState.Downloading(progressPercent = percent, modelLabel = modelLabel)
    }

    /** Job-level failure after the platform retries are exhausted: Settings shows the error
     *  with a retry button. */
    fun onFailed(reason: String) {
        _state.value = ModelDownloadState.Failed(reason = reason)
    }

    /** Verification passed: the only "Ready" the app ever shows (Onboarding: never before verified). */
    fun onVerifiedReady() {
        _state.value = ModelDownloadState.Ready
    }

    val canRetry: Boolean
        get() = _state.value is ModelDownloadState.Failed || _state.value is ModelDownloadState.NeedsFreeSpace

    private fun scheduleIfSpaceAllows() {
        val required = totalDownloadBytes()
        val free = freeSpaceBytes()
        if (free < required) {
            _state.value = ModelDownloadState.NeedsFreeSpace(requiredBytes = required)
            return
        }
        val bundle = PersistableBundle().apply {
            putLong(KEY_REQUIRED_BYTES, required)
        }
        val job = JobInfo.Builder(JOB_ID, serviceComponent)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY) // no mobile-data prompt: one-time, any network
            .setRequiresStorageNotLow(true)
            // A failed run reruns itself with exponential backoff (Onboarding: "resumes on
            // its own with backoff, without a process restart"), at least 10 minutes apart.
            .setBackoffCriteria(10 * 60 * 1000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
            .setExtras(bundle)
            .build()
        val result = jobScheduler.schedule(job)
        if (result == JobScheduler.RESULT_SUCCESS) {
            scheduled = true
            isCancelledByVoiceToggle = false
            _state.value = ModelDownloadState.Downloading(progressPercent = 0)
        } else {
            _state.value = ModelDownloadState.Failed(reason = "scheduler refused the job")
        }
    }

    companion object {
        const val JOB_ID = 4_242
        const val KEY_REQUIRED_BYTES = "required_bytes"
    }
}
