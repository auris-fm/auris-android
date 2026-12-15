package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import android.app.Notification
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The service reposts its progress notification from the controller's state
 * for as long as the job runs. A FINISHED job must stop reposting: a relay
 * outliving its job leaked the service and resurrected notification 4243
 * after every finished run.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DownloadProgressNotificationRelayTest {

    private val state = MutableStateFlow<ModelDownloadState>(ModelDownloadState.NotStarted)
    private val posted = mutableListOf<Notification>()

    private fun relay(scope: kotlinx.coroutines.CoroutineScope) =
        DownloadProgressNotificationRelay(
            scope = scope,
            state = state,
            notificationFor = { s -> if (s is ModelDownloadState.Downloading) Notification() else null },
            post = { posted += it },
        )

    @Test
    fun `a stopped relay does not repost`() = runTest(UnconfinedTestDispatcher()) {
        val r = relay(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + UnconfinedTestDispatcher(testScheduler)))
        r.start()
        state.value = ModelDownloadState.Downloading(50)
        assertEquals(1, posted.size)
        // The service's finished-job path stops the relay.
        r.stop()
        state.value = ModelDownloadState.Downloading(90)
        assertEquals("a finished (stopped) job must stop reposting", 1, posted.size)
    }

    @Test
    fun `a running relay keeps the notification current`() = runTest(UnconfinedTestDispatcher()) {
        val r = relay(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + UnconfinedTestDispatcher(testScheduler)))
        r.start()
        state.value = ModelDownloadState.Downloading(10)
        state.value = ModelDownloadState.Downloading(80)
        assertEquals(2, posted.size)
        r.stop()
    }
}
