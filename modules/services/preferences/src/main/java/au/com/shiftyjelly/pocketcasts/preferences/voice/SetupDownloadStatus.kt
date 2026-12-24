package au.com.shiftyjelly.pocketcasts.preferences.voice

import kotlinx.coroutines.flow.StateFlow

/** What step 3 needs to know about the models download: how far along, and whether done. */
data class SetupDownloadProgress(
    /** The download's percent (0..100); only meaningful while [ready] is false. */
    val percent: Int,
    /** The downloaded models are verified and on disk. */
    val ready: Boolean,
)

/** The models download as setup's step 3 sees it (voice-control-core.md). */
interface SetupDownloadStatus {
    val progress: StateFlow<SetupDownloadProgress>
}
