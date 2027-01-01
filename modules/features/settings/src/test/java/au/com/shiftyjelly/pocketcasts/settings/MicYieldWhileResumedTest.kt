package au.com.shiftyjelly.pocketcasts.settings

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.MicYieldRequest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Help & feedback releases the mic to the keyboard while its page is on screen: the observer
 * opens the voice gate's yield request on resume and closes it on pause or destruction, so the
 * IME's voice input works and leaving the page always gives the mic back.
 */
@RunWith(RobolectricTestRunner::class)
class MicYieldWhileResumedTest {

    private fun owner(): Owner {
        return Owner()
    }

    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }

    @Test
    fun `resume opens the request and pause closes it`() {
        val request = MicYieldRequest()
        val owner = owner()
        owner.registry.addObserver(MicYieldWhileResumed(request))
        val registry = (owner.lifecycle as LifecycleRegistry)

        registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        assertTrue(request.open.value)

        registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        assertFalse(request.open.value)

        registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        assertTrue(request.open.value)
    }

    @Test
    fun `destroying the screen closes the request`() {
        val request = MicYieldRequest()
        val owner = owner()
        owner.registry.addObserver(MicYieldWhileResumed(request))
        (owner.lifecycle as LifecycleRegistry).handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        assertTrue(request.open.value)

        (owner.lifecycle as LifecycleRegistry).handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        assertFalse(request.open.value)
    }
}
