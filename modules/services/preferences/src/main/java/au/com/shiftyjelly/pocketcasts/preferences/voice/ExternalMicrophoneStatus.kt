package au.com.shiftyjelly.pocketcasts.preferences.voice

import kotlinx.coroutines.flow.StateFlow

/**
 * The external microphone setup's headset step sees — the same device list the voice gate
 * listens through (a wired, Bluetooth SCO or BLE headset input). The voice module binds the
 * implementation over its audio route monitor; the setup step reads it to show the connected
 * microphone and to decide whether "Continue" is available.
 */
interface ExternalMicrophoneStatus {
    /**
     * The connected external microphone's platform product name, or null when none is connected.
     * A connected microphone may have a blank name; the caller falls back to the generic
     * connected label for that.
     */
    val name: StateFlow<String?>
}
