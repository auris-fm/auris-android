package au.com.shiftyjelly.pocketcasts.voicecontrol.setup

import au.com.shiftyjelly.pocketcasts.coroutines.di.ApplicationScope
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupDownloadProgress
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupDownloadStatus
import au.com.shiftyjelly.pocketcasts.voicecontrol.download.ModelDownloadController
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn

/**
 * The models download as setup's practice step sees it: the download controller's state, as
 * percent while downloading and ready once the files are on disk.
 */
@Singleton
class SetupDownloadStatusRelay @Inject constructor(
    controller: ModelDownloadController,
    @ApplicationScope scope: CoroutineScope,
) : SetupDownloadStatus {

    @OptIn(ExperimentalCoroutinesApi::class)
    override val progress: StateFlow<SetupDownloadProgress> = controller.state
        .mapLatest { state ->
            when (state) {
                is ModelDownloadState.Downloading -> SetupDownloadProgress(percent = state.progressPercent, ready = false)
                ModelDownloadState.Ready -> SetupDownloadProgress(percent = 100, ready = true)
                else -> SetupDownloadProgress(percent = 0, ready = false)
            }
        }
        .stateIn(scope, SharingStarted.Eagerly, SetupDownloadProgress(percent = 0, ready = false))
}
