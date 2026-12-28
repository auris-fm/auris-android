package au.com.shiftyjelly.pocketcasts.voicecontrol.setup

import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupWakeWordSignal
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow

/**
 * Carries "the bundled wake-word stage heard the name" from the engine to setup's step 3 screen.
 * One relay per process: the engine publishes, the screen collects while it is open.
 */
@Singleton
class SetupWakeWordRelay @Inject constructor() : SetupWakeWordSignal {

    private val events = MutableSharedFlow<Unit>(extraBufferCapacity = 16)

    override val heard: Flow<Unit> = events

    /** Called from the wake-word stage, once per detection. */
    fun wakeWordHeard() {
        events.tryEmit(Unit)
    }
}
