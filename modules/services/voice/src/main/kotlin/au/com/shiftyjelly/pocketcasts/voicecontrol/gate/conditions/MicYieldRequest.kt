package au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Who is asking the voice microphone to stand down: a UI surface that needs the mic itself
 * (Help & feedback, so the keyboard's voice input can use it). The page sets this while it is
 * in the foreground; [NotYieldingMicCondition] turns it into a gate block, so the release and the
 * reacquire ride the same service path an incoming call or another app playing already uses.
 */
class MicYieldRequest {
    private val mutableOpen = MutableStateFlow(false)

    /** True while a surface that needs the microphone itself is open. */
    val open: StateFlow<Boolean> = mutableOpen

    fun setOpen(open: Boolean) {
        mutableOpen.value = open
    }
}
