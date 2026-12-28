package au.com.shiftyjelly.pocketcasts.preferences.voice

import kotlinx.coroutines.flow.Flow

/**
 * The bundled wake-word stage reporting that it heard the name. Setup's step 3 runs only that
 * stage (voice-control-core.md: the step-3 `ModelsReady` exception) and waits on this to confirm
 * "I heard you".
 */
interface SetupWakeWordSignal {

    /** One emission per detection, while the pipeline is listening. */
    val heard: Flow<Unit>
}
