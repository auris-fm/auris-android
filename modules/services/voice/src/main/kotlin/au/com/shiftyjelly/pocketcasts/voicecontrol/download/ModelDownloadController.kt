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

    /** Completed by the first disk check, so a listening start seconds after process start
     *  can WAIT for it instead of reading NotStarted and stopping — the startup race
     *  in the gate. */
    private val diskChecked = kotlinx.coroutines.CompletableDeferred<Unit>()

    /** Resolved when the first foreground schedule attempt has finished (scheduled,
     *  refused, or not needed). The intro's launch screen waits on this before
     *  advancing: step 1 ends once the download has been scheduled. */
    private val scheduleAttempted = kotlinx.coroutines.CompletableDeferred<Unit>()

    /** Running high-water mark of the byte-weighted overall percentage: the "· N%" line
     *  only ever goes up, even when a new file resets the per-file counter. */
    private var overallHighWaterPercent = 0

    init {
        scope.launch {
            managerState().collect { progress ->
                val pct = overallPercent(progress)
                if (pct > overallHighWaterPercent) overallHighWaterPercent = pct
                if (_state.value is ModelDownloadState.Downloading) {
                    val shown = (_state.value as ModelDownloadState.Downloading).progressPercent
                    if (overallHighWaterPercent != shown) {
                        // The number the in-app line displays: debug-level,
                        // change-only, so a file boundary shows
                        // the set total holding or rising while a per-file
                        // counter resets.
                        timber.log.Timber.d("voice download progress: %d%% (set total)", overallHighWaterPercent)
                    }
                    _state.value = ModelDownloadState.Downloading(progressPercent = overallHighWaterPercent)
                }
            }
        }
        scope.launch { refreshFromDisk() }
    }

    /** Bytes still to write when the job was scheduled (the set total); percent is measured
     *  against it, not against per-seen-file sums that hit 100% when the FIRST file finishes
     *  and then stick there via the high-water mark. */
    private var downloadTotalBytes = 0L

    /** Overall percent: bytes still to write against the set total — captured at schedule
     *  time, or recovered from the pending job's extras / a one-time recompute on the
     *  resume path (a fresh process that never scheduled). */
    private fun overallPercent(progress: ModelDownloadController.DownloadProgress?): Int {
        if (downloadTotalBytes <= 0) {
            // Resume path: the process died mid-download and the job is
            // still pending, so nothing scheduled in this process. The set total is in the
            // job's extras; recompute from the missing bytes once as a last resort.
            downloadTotalBytes = jobScheduler.getPendingJob(JOB_ID)
                ?.extras
                ?.getLong(KEY_REQUIRED_BYTES, 0L)
                ?.takeIf { it > 0 }
                ?: missingBytes()
        }
        if (downloadTotalBytes <= 0) return 0
        // Never the seen-file sums: those hit 100% when the FIRST file finishes.
        return ((downloadTotalBytes - missingBytes()) * 100 / downloadTotalBytes).toInt().coerceIn(0, 100)
    }

    /** The disk-derived state, ready to be read by the listening gate: waits for the first
     *  verification instead of racing it. */
    suspend fun awaitDiskState(): ModelDownloadState {
        diskChecked.await()
        return state.value
    }

    /** Resolves once the first foreground schedule attempt has finished — scheduled,
     *  refused (the next foreground retries), or not needed (files already verified,
     *  or a language with no voice support). */
    suspend fun awaitScheduleAttempted() {
        scheduleAttempted.await()
    }

    /** Derive the state from disk. Verified files mean Ready — the only Ready the app ever
     *  shows. Anything else leaves the state to the download job. */
    private suspend fun refreshFromDisk() {
        try {
            if (_state.value is ModelDownloadState.Ready) return
            if (verifyReadyOnDisk()) {
                _state.value = ModelDownloadState.Ready
            }
        } finally {
            diskChecked.complete(Unit)
        }
    }

    /** Launch path. Verifies from disk but does NOT schedule: a user-initiated job can only
     *  be scheduled while the app is visible, and a process started in the background would
     *  crash the scheduler. The first schedule happens on the first foreground (see
     *  [onAppForegrounded]), which is the launch the user sees. */
    fun refreshOnStart() {
        scope.launch {
            if (!languageSupport.isSupported()) {
                // Nothing downloads; the language offer lives in the onboarding flow (part C).
                _state.value = ModelDownloadState.NotStarted
                return@launch
            }
            refreshFromDisk()
        }
    }

    /** The app came to the foreground: schedule when the files are still missing. A schedule
     *  the platform refuses (app not visible, job replaced) is caught — never a crash — and
     *  the next foreground tries again. */
    fun onAppForegrounded() {
        scope.launch {
            try {
                refreshFromDisk()
                if (_state.value is ModelDownloadState.Ready) return@launch
                // Scheduling an already-running JOB_ID STOPS and replaces it:
                // a user who switches away mid-download must not kill it by coming back.
                if (jobScheduler.getPendingJob(JOB_ID) != null) return@launch
                try {
                    scheduleIfSpaceAllows()
                } catch (e: Exception) {
                    timber.log.Timber.w(e, "model download schedule refused; the next foreground retries")
                }
            } finally {
                scheduleAttempted.complete(Unit)
            }
        }
    }

    /** The intro offer's language choice: derive the state for the new language and
     *  schedule its download once (the app is visible; the next foreground skips while
     *  the job is pending). */
    fun onLanguageChosen() {
        scope.launch {
            try {
                refreshFromDisk()
                if (_state.value is ModelDownloadState.Ready) return@launch
                if (jobScheduler.getPendingJob(JOB_ID) != null) return@launch
                scheduleIfSpaceAllows()
            } catch (e: Exception) {
                timber.log.Timber.w(e, "schedule after language choice refused; the next foreground retries")
            }
        }
    }

    /** Retry path for the NeedsFreeSpace and Failed states (Settings → Voice Control buttons;
     *  a Settings tap happens with the app visible, so the schedule is allowed). */
    fun retryFrom(previous: ModelDownloadState) {
        when (previous) {
            is ModelDownloadState.NeedsFreeSpace, is ModelDownloadState.Failed -> {
                scope.launch {
                    try {
                        scheduleIfSpaceAllows()
                    } catch (e: Exception) {
                        timber.log.Timber.w(e, "model download schedule refused; the next foreground retries")
                    }
                }
            }

            else -> Unit
        }
    }

    /** The platform job started (onStartJob): records the set total from the job's extras
     *  and marks the state Downloading. Needed because on the resume path the pending job
     *  means no schedule ran in this process, and without this the state would sit at
     *  NotStarted — the notification would freeze at 0% for the whole resumed download. */
    fun onJobStarted(totalBytes: Long) {
        if (totalBytes > downloadTotalBytes) downloadTotalBytes = totalBytes
        if (_state.value !is ModelDownloadState.Downloading && _state.value !is ModelDownloadState.Ready) {
            _state.value = ModelDownloadState.Downloading(progressPercent = 0)
        }
    }

    /** The last percentage logged by [onProgress]; the log is change-only. */
    private var lastLoggedPercent = -1

    /** Progress callback from the platform job (its notification carries the same numbers). */
    fun onProgress(percent: Int, modelLabel: String = "") {
        // Debug-level, change-only: the on-device proof reads
        // the set-total number the in-app line displays next to the per-file
        // logs; a repeating percent logs nothing.
        if (percent != lastLoggedPercent) {
            timber.log.Timber.d("voice download progress: %d%% (set total, %s)", percent, modelLabel)
            lastLoggedPercent = percent
        }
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
        // The set total for the overall percent: everything still to write now.
        if (required > downloadTotalBytes) downloadTotalBytes = required
        // Callers already guard visibility (foreground / Settings retry); a still-refused
        // schedule must surface as a caught exception, not a process crash.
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
            // A refused schedule is not a download. Saying nothing is right — the user did
            // nothing wrong and Settings shows no error — but leaving a Downloading behind is
            // not: no job owns it, so the "Getting voice ready · N%" line would wait forever
            // with nothing to retry. Fall back to the state the next foreground schedules
            // from, and log the refusal.
            if (_state.value is ModelDownloadState.Downloading) {
                _state.value = ModelDownloadState.NotStarted
            }
            timber.log.Timber.w("model download schedule refused; the next foreground retries")
        }
    }

    /** Byte-weighted download progress across the whole model set. */
    data class DownloadProgress(val bytesDone: Long, val bytesTotal: Long)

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
