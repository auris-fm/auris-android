package au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation

import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsOutdatedReading
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/**
 * The terms wake (docs/specs/accounts.md#accounts): held recordings have no retry deadline, so
 * the ONLY thing that wakes the upload loop while the hold stands is the hold lifting — the
 * acceptance. Starting the wake while already held must not fire; the lift fires exactly once;
 * a later re-hold never fires.
 */
class TermsWakeOnLiftTest {

    private class MutableReading(initial: Boolean) : TermsOutdatedReading {
        val flow = MutableStateFlow(initial)
        override val outdated: StateFlow<Boolean> = flow
    }

    @Test
    fun `the hold lifting wakes the loop - nothing else does`() = runTest {
        val reading = MutableReading(initial = true)
        val wakes = AtomicInteger(0)
        val scope = CoroutineScope(Dispatchers.Unconfined)
        startTermsWake(scope, reading) { wakes.incrementAndGet() }
        withTimeout(2_000) {
            while (wakes.get() != 0) fail("starting while held must not fire")
            reading.flow.value = false
            while (wakes.get() < 1) yield()
        }
        assertEquals("the lift fires exactly once", 1, wakes.get())

        // A later re-hold (a new terms version) must not fire the wake: only lifts do.
        reading.flow.value = true
        yield()
        yield()
        assertEquals(1, wakes.get())
        scope.cancel()
    }
}
