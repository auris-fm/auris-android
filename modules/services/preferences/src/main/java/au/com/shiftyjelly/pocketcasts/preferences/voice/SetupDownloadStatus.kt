package au.com.shiftyjelly.pocketcasts.preferences.voice

import kotlinx.coroutines.flow.StateFlow

/** What the practice step needs to know about the models download: how far along, and whether done. */
data class SetupDownloadProgress(
    /** The download's percent (0..100); only meaningful while [ready] is false. */
    val percent: Int,
    /** The models the practice needs are on disk. */
    val ready: Boolean,
)

/** The models download as setup's practice step sees it (voice-control-core.md, step 4). */
interface SetupDownloadStatus {
    val progress: StateFlow<SetupDownloadProgress>
}
