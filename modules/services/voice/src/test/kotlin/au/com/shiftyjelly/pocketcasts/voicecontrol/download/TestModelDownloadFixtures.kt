package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import kotlinx.coroutines.flow.MutableStateFlow
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/** Test fixture: a download controller whose state is verified-ready. */
object TestModelDownloadFixtures {
    fun readyController(): ModelDownloadController = mock {
        on { state }.thenReturn(MutableStateFlow(ModelDownloadState.Ready))
        // The service gate now AWAITS the first disk check.
        on { awaitDiskState() }.thenReturn(ModelDownloadState.Ready)
    }

    /** The download has not started (or nothing verified yet): the start must be refused. */
    fun notReadyController(): ModelDownloadController = mock {
        on { state }.thenReturn(MutableStateFlow(ModelDownloadState.NotStarted))
        on { awaitDiskState() }.thenReturn(ModelDownloadState.NotStarted)
    }

    /**
     * A controller whose [ModelDownloadController.state] is [state], and whose disk check answers
     * its current value: the test moves the download (`Downloading` -> `Ready`, ...) and the gate
     * and the service see exactly what production's controller would report.
     */
    fun controllerFollowing(state: MutableStateFlow<ModelDownloadState>): ModelDownloadController = mock {
        on { this.state }.thenReturn(state)
        on { awaitDiskState() }.thenAnswer { state.value }
    }
}
