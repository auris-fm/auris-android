package au.com.shiftyjelly.pocketcasts.preferences.voice

import kotlinx.coroutines.flow.StateFlow

/**
 * Whether the microphone is actually capturing right now (the voice service's own listening
 * state). Setup's wake-word step counts a miss only while capture is running: time blocked by the
 * gate or lost with the microphone does not count.
 */
interface SetupCaptureStatus {
    val capturing: StateFlow<Boolean>
}
