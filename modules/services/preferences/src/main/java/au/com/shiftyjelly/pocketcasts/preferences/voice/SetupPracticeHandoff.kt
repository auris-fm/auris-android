package au.com.shiftyjelly.pocketcasts.preferences.voice

/**
 * The practice step's voice handoff: a recognized playback command is offered here first, while
 * step 4 is on screen, so the practice clip takes it instead of the person's episode. Only the
 * command the step is waiting for is taken; everything else falls through to the pipeline.
 */
interface SetupPracticeHandoff {

    /**
     * The command the practice step is waiting for, as it arrives from the voice pipeline.
     * A command the step took returns true and the pipeline runs nothing else for it.
     */
    fun take(command: SetupPracticeCommand): Boolean

    /** Installs the step's handler; `clear` removes it when the step goes away. */
    fun install(handler: (SetupPracticeCommand) -> Boolean)

    fun clear()
}

/**
 * The three practice commands, in the order the spec fixes them, plus the state the step reaches
 * once all three are confirmed (from the setup flow's practice step, voice-control-core.md).
 */
enum class SetupPracticeCommand {
    Pause,
    Play,
    SkipAhead,
    Done,
    ;

    /** The skip asks for this many seconds ahead, and only this command asks for a jump. */
    val skipSeconds: Int?
        get() = if (this == SkipAhead) SKIP_SECONDS else null

    companion object {
        const val SKIP_SECONDS: Int = 30
    }
}
