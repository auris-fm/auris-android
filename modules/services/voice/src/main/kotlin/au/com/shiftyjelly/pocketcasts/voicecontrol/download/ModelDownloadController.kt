package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.os.PersistableBundle
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Owns the FIRST-LAUNCH model download decision (Onboarding, "Model download"): schedule the
 * platform download job, refuse without free space, expose the state the in-app
 * "Getting voice ready · N%" line and Settings read.
 *
 * The state SURVIVES PROCESS DEATH: at creation and on every launch the controller derives
 * its state from disk with the same verification the listening service used to run. A later
 * launch with files still missing (a download interrupted by process death, or a later
 * install) reschedules the job — the download is never gated on "first launch only" having
 * been observed.
 *
 * The platform mechanism is a user-initiated data-transfer JobInfo (minSdk 35); this class
 * never knows how the job notifies, and it never waits for the microphone permission: the
 * request belongs to the onboarding flow or Settings.
 */
@Singleton
class ModelDownloadController @Inject constructor(
    @VerifyReadyOnDisk private val verifyReadyOnDisk: DiskVerifier,
    @MissingBytes private val missingBytes: MissingBytesFn,
    @FreeSpaceBytes private val freeSpaceBytes: FreeSpaceFn,
    private val languageSupport: VoiceLanguageSupport,
    private val jobScheduler: JobScheduler,
    private val serviceComponent: ComponentName,
    @DownloadManagerState private val managerState: ManagerStateFn,
    @DownloadScope private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow<ModelDownloadState>(ModelDownloadState.NotStarted)
    val state: StateFlow<ModelDownloadState> = _state.asStateFlow()

    /** Per-file progress from the downloader flows into the public state: the "· N%" line
     *  and the notification move with real bytes. */
    init {
        scope.launch {
            managerState().collect { newState ->
                if (newState is ModelDownloadState.Downloading) {
                    _state.value = newState
                }
            }
        }
        scope.launch { refreshFromDisk() }
    }

    /** Derive the state from disk. Verified files mean Ready — the only Ready the app ever
     *  shows. Anything else leaves the state to the download job. */
    private suspend fun refreshFromDisk() {
        if (_state.value is ModelDownloadState.Ready) return
        if (verifyReadyOnDisk()) {
            _state.value = ModelDownloadState.Ready
        }
    }

    /** Launch path. First launch schedules; a LATER launch reschedules when the files are
     *  still missing, so an interrupted download restarts without a process-restart rule. */
    fun startIfFirstLaunch(firstLaunch: Boolean) {
        scope.launch {
            if (!languageSupport.isSupported()) {
                // Nothing downloads; the language offer lives in the onboarding flow (part C).
                _state.value = ModelDownloadState.NotStarted
                return@launch
            }
            refreshFromDisk()
            if (_state.value !is ModelDownloadState.Ready) {
                scheduleIfSpaceAllows()
            }
        }
    }

    /** Retry path for the NeedsFreeSpace and Failed states (Settings → Voice Control buttons). */
    fun retryFrom(previous: ModelDownloadState) {
        when (previous) {
            is ModelDownloadState.NeedsFreeSpace, is ModelDownloadState.Failed -> {
                scope.launch { scheduleIfSpaceAllows() }
            }
            else -> Unit
        }
    }

    /** Progress callback from the platform job (its notification carries the same numbers). */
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
        // The check covers the files still to be written (Onboarding: "the total size of the
        // files"), so a mostly-downloaded set does not demand the full floor again.
        val required = missingBytes()
        if (required <= 0) {
            // Nothing left to write: the job itself will verify and report Ready.
            scheduleJob(required)
            return
        }
        val free = freeSpaceBytes()
        if (free < required) {
            _state.value = ModelDownloadState.NeedsFreeSpace(requiredBytes = required)
            return
        }
        scheduleJob(required)
    }

    private fun scheduleJob(required: Long) {
        val bundle = PersistableBundle().apply {
            putLong(KEY_REQUIRED_BYTES, required)
        }
        val job = JobInfo.Builder(JOB_ID, serviceComponent)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY) // one-time, any network
            .setRequiresStorageNotLow(true)
            // USER-INITIATED data transfer: runs in the foreground-service tier for as long
            // as the notification shows, instead of the ~10-minute regular-job budget.
            .setUserInitiated(true)
            .setEstimatedNetworkBytes(ESTIMATED_NETWORK_BYTES, ESTIMATED_NETWORK_BYTES)
            // A failed run reruns itself with exponential backoff (Onboarding: "resumes on
            // its own with backoff, without a process restart"), at least 10 minutes apart.
            .setBackoffCriteria(10 * 60 * 1000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
            .setExtras(bundle)
            .build()
        val result = jobScheduler.schedule(job)
        if (result == JobScheduler.RESULT_SUCCESS) {
            if (_state.value !is ModelDownloadState.Downloading && _state.value !is ModelDownloadState.Ready) {
                _state.value = ModelDownloadState.Downloading(progressPercent = 0)
            }
        } else {
            _state.value = ModelDownloadState.Failed(reason = "scheduler refused the job")
        }
    }

    companion object {
        const val JOB_ID = 4_242
        const val KEY_REQUIRED_BYTES = "required_bytes"

        /** Rough byte count for the whole set; the manifests carry no per-file sizes, so the
         *  estimate stays until real sizes are published. Only ever charged to MISSING files
         *  via [missingBytes]. */
        const val ASR_SET_ESTIMATE_BYTES: Long = 600L * 1000 * 1000
        const val ESTIMATED_NETWORK_BYTES: Long = 600L * 1000 * 1000
    }
}
