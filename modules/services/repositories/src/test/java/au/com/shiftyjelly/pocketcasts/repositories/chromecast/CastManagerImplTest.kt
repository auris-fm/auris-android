package au.com.shiftyjelly.pocketcasts.repositories.chromecast

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import au.com.shiftyjelly.pocketcasts.preferences.CastEntrypoint
import com.automattic.eventhorizon.EventHorizon
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner

/**
 * Cast setup must not touch GMS on the thread that constructs [CastManagerImpl]: the ANR trace of
 * a cold start showed the main thread blocked inside `CastContext.getSharedInstance` while
 * Application.onCreate built the graph. The loader is called on the injected dispatcher and its
 * results are delivered on the (background) executor the loader was handed — never inline.
 */
@RunWith(RobolectricTestRunner::class)
class CastManagerImplTest {

    /** A dispatcher that never runs work inline: it queues it for the test to flush. */
    private class QueueingDispatcher : CoroutineDispatcher() {
        val queued = mutableListOf<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queued += block
        }
    }

    /** A loader that records how it was called, and never needs a real CastContext. */
    private class RecordingLoader : CastContextLoader {
        var callCount = 0
        var calledOnThread: Thread? = null
        var executor: Executor? = null

        override fun load(context: Context, executor: Executor): Task<CastContext> {
            callCount++
            calledOnThread = Thread.currentThread()
            this.executor = executor
            // A failed result is enough to exercise the listeners; GMS is not on the test classpath.
            return Tasks.forException(IllegalStateException("no GMS in tests"))
        }
    }

    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @After
    fun resetEntrypoint() {
        CastEntrypoint.setEnabledForTesting(false)
    }

    @Test
    fun `construction does not call the loader on the calling thread`() {
        CastEntrypoint.setEnabledForTesting(true)
        val dispatcher = QueueingDispatcher()
        val loader = RecordingLoader()

        CastManagerImpl(
            context = context,
            eventHorizon = mock<EventHorizon>(),
            castContextLoader = loader,
            initDispatcher = dispatcher,
            scope = CoroutineScope(SupervisorJob() + dispatcher),
        )

        assertEquals("the loader ran inline during construction", 0, loader.callCount)
        // The setup is queued for the injected dispatcher, not run on the calling thread.
        assertEquals(1, dispatcher.queued.size)
    }

    @Test
    fun `the loader runs on the injected dispatcher with a background executor`() = runBlocking {
        CastEntrypoint.setEnabledForTesting(true)
        val dispatcher = QueueingDispatcher()
        val loader = RecordingLoader()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)

        CastManagerImpl(
            context = context,
            eventHorizon = mock<EventHorizon>(),
            castContextLoader = loader,
            initDispatcher = dispatcher,
            scope = scope,
        )

        // Flush the queued setup by running it on a dedicated thread (the "injected dispatcher").
        val latch = CountDownLatch(1)
        var ran: Throwable? = null
        Thread {
            try {
                dispatcher.queued.forEach { it.run() }
            } catch (t: Throwable) {
                ran = t
            }
            latch.countDown()
        }.start()
        assertTrue("the setup never ran", latch.await(10, TimeUnit.SECONDS))
        assertNull("the setup crashed", ran)

        assertEquals(1, loader.callCount)
        assertNotNull(loader.executor)
        // The result executor is a background executor (a Dispatchers.Default worker), not main.
        val executorThread = executorThreadOf(loader.executor)
        assertFalse("results delivered on main", executorThread == "main")
    }

    @Test
    fun `a failed load is caught, not thrown to the constructor`() = runBlocking {
        CastEntrypoint.setEnabledForTesting(true)
        val dispatcher = QueueingDispatcher()
        val loader = RecordingLoader()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)

        CastManagerImpl(
            context = context,
            eventHorizon = mock<EventHorizon>(),
            castContextLoader = loader,
            initDispatcher = dispatcher,
            scope = scope,
        )

        val latch = CountDownLatch(1)
        var crashed: Throwable? = null
        Thread {
            try {
                dispatcher.queued.forEach { it.run() }
            } catch (t: Throwable) {
                crashed = t
            }
            latch.countDown()
        }.start()
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        // The loader always fails here; the setup must swallow it.
        assertNull(crashed)
    }

    private fun executorThreadOf(executor: Executor?): String {
        val observed = ArrayBlockingQueue<String>(1)
        executor?.execute { observed.add(Thread.currentThread().name) }
        return observed.poll(5, TimeUnit.SECONDS) ?: "unknown"
    }
}
