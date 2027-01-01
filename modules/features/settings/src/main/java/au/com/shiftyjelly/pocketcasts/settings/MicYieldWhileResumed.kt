package au.com.shiftyjelly.pocketcasts.settings

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.MicYieldRequest

/**
 * Releases the mic for the keyboard while Help & feedback is on screen: the voice gate's
 * conflicts rule sees the request open and stops listening, so the IME's voice input works
 * (docs/specs/onboarding.md). Registered on the fragment's lifecycle; the request closes on
 * pause or destruction, not just on pause, so leaving the screen always yields.
 */
class MicYieldWhileResumed(private val request: MicYieldRequest) : DefaultLifecycleObserver {
    override fun onResume(owner: LifecycleOwner) {
        request.setOpen(true)
    }

    override fun onPause(owner: LifecycleOwner) {
        request.setOpen(false)
    }

    override fun onDestroy(owner: LifecycleOwner) {
        request.setOpen(false)
    }
}
