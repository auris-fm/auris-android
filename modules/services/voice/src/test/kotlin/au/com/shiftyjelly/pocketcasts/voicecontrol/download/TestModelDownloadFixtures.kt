package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import kotlinx.coroutines.flow.MutableStateFlow
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/** Test fixture: a download controller whose state is verified-ready. */
object TestModelDownloadFixtures {
    fun readyController(): ModelDownloadController = mock {
        on { state }.thenReturn(MutableStateFlow(ModelDownloadState.Ready))
        // The service gate now AWAITS the first disk check (review round 3).
        on { awaitDiskState() }.thenReturn(ModelDownloadState.Ready)
    }
}
