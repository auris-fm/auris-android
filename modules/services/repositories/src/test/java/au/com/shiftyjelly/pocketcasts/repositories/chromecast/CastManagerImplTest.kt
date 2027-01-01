package au.com.shiftyjelly.pocketcasts.repositories.chromecast

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import au.com.shiftyjelly.pocketcasts.preferences.CastEntrypoint
import com.automattic.eventhorizon.EventHorizon
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.tasks.Task
import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner

/**
 * With the Cast entrypoints off, constructing [CastManagerImpl] must not load GMS at all: the
 * ANR trace of a cold start had the main thread inside `CastContext.getSharedInstance` while
 * Application.onCreate built the graph.
 */
@RunWith(RobolectricTestRunner::class)
class CastManagerImplTest {

    /** A loader that records how it was called; GMS is not on the test classpath. */
    private class RecordingLoader : CastContextLoader {
        var callCount = 0

        override fun load(context: Context, executor: Executor): Task<CastContext> {
            callCount++
            return mock()
        }
    }

    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun `construction does not call the loader while the entrypoints are off`() {
        assertEquals(false, CastEntrypoint.ENABLED)

        val loader = RecordingLoader()
        CastManagerImpl(
            context = context,
            eventHorizon = mock<EventHorizon>(),
            castContextLoader = loader,
        )

        assertEquals("the loader ran during construction with the entrypoints off", 0, loader.callCount)
    }
}
