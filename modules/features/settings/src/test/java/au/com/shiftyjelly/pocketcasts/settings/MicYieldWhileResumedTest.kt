package au.com.shiftyjelly.pocketcasts.settings

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.testing.TestLifecycleOwner
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.MicYieldRequest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Help & feedback releases the mic to the keyboard while its page is on screen: the observer
 * opens the voice gate's yield request on resume and closes it on pause, so the IME's voice
 * input works and leaving the page always gives the mic back.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MicYieldWhileResumedTest {

    @Test
    fun `resume opens the request and pause closes it`() {
        val request = MicYieldRequest()
        val owner = TestLifecycleOwner(initialState = Lifecycle.State.INITIALIZED, coroutineDispatcher = UnconfinedTestDispatcher())
        owner.lifecycle.addObserver(MicYieldWhileResumed(request))

        owner.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        assertTrue(request.open.value)

        owner.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        assertFalse(request.open.value)

        owner.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        assertTrue(request.open.value)
    }

    @Test
    fun `destroying the screen closes the request`() {
        val request = MicYieldRequest()
        val owner = TestLifecycleOwner(initialState = Lifecycle.State.RESUMED, coroutineDispatcher = UnconfinedTestDispatcher())
        owner.lifecycle.addObserver(MicYieldWhileResumed(request))
        assertTrue(request.open.value)

        owner.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        assertFalse(request.open.value)
    }
}
