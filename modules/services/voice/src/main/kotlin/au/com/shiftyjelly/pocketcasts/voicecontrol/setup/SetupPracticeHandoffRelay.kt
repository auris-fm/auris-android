package au.com.shiftyjelly.pocketcasts.voicecontrol.setup

import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupPracticeCommand
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupPracticeHandoff
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The practice step's voice handoff: the pipeline offers a recognized command here first, while
 * step 4 is on screen, so the practice clip takes it instead of the person's episode. One relay
 * per process: the step installs its handler while it is up and clears it when it goes away.
 */
@Singleton
class SetupPracticeHandoffRelay @Inject constructor() : SetupPracticeHandoff {

    @Volatile
    private var handler: ((SetupPracticeCommand) -> Boolean)? = null

    override fun install(handler: (SetupPracticeCommand) -> Boolean) {
        this.handler = handler
    }

    override fun clear() {
        handler = null
    }

    override fun take(command: SetupPracticeCommand): Boolean = handler?.invoke(command) ?: false

    companion object {
        /**
         * Maps the pipeline's playback intents onto the practice commands. Practice asks for
         * exactly three: pause, play, and a 30-second jump ahead — nothing else is offered to it.
         */
        fun commandFor(intent: VoiceIntent): SetupPracticeCommand? = when (intent) {
            VoiceIntent.Playback.Pause -> SetupPracticeCommand.Pause

            VoiceIntent.Playback.Resume -> SetupPracticeCommand.Play

            is VoiceIntent.Playback.SeekRelative -> {
                val forward = intent.direction != "backward"
                // The practice's thirty seconds, or a forward skip with no amount stated
                // ("skip ahead" without a number): on step 4 the practice is what is playing, so
                // its jump is the practice's thirty seconds, not the app's configured interval. A
                // backward skip belongs to the person's episode, never to practice.
                val practiceJump = intent.deltaSeconds == SetupPracticeCommand.SKIP_SECONDS || intent.deltaSeconds == null
                if (forward && practiceJump) SetupPracticeCommand.SkipAhead else null
            }

            else -> null
        }
    }
}
