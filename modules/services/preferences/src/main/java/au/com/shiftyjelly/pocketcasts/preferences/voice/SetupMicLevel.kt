package au.com.shiftyjelly.pocketcasts.preferences.voice

import kotlinx.coroutines.flow.StateFlow

/**
 * The microphone's live input level, normalised to 0…1 (0 silent, 1 loud speech) while capture is
 * running, 0 whenever it is not. Setup's wake-word step drives its wave from this: a real level,
 * computed in the capture loop and dropped — nothing recorded, buffered or sent.
 */
interface SetupMicLevel {
    val level: StateFlow<Float>
}
