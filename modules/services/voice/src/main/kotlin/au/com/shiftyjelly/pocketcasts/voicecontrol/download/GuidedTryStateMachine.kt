package au.com.shiftyjelly.pocketcasts.voicecontrol.download

/**
 * The guided first try's sheet state (spec onboarding.md, guided first try):
 * the three commands show at once and are done in order; a line is ticked
 * only when its recognized voice command runs and the player's real state
 * confirms it. It can be dismissed at any point, and is never offered again
 * once finished or dismissed.
 */
object GuidedTryStateMachine {

    /** The three commands, in the order the sheet does them. */
    enum class Command { Pause, Play, SkipAhead }

    enum class Phase {
        /** The sheet is over the player; lines await their commands in order. */
        Showing,

        /** All three commands confirmed; the offer is spent. */
        Finished,

        /** The user dismissed the sheet; the offer is spent. */
        Dismissed,
    }

    sealed interface Event {
        /** A recognized command ran and the player's real state confirmed it. */
        data class Confirmed(val command: Command) : Event

        /** The user dismissed the sheet. */
        data object Dismissed : Event
    }

    /** The sheet's order, fixed by the spec. */
    val ORDER = listOf(Command.Pause, Command.Play, Command.SkipAhead)

    data class State(
        val ticked: Set<Command> = emptySet(),
        val phase: Phase = Phase.Showing,
    ) {
        /** The line the sheet is waiting for: the first not-yet-ticked one. */
        val current: Command? get() = ORDER.firstOrNull { it !in ticked }
    }

    fun initial(): State = State()

    fun reduce(state: State, event: Event): State {
        if (state.phase != Phase.Showing) return state
        return when (event) {
            is Event.Confirmed -> {
                // In order only: a command for a later line ticks nothing — a
                // tap, a seek or any other non-voice path never reaches here,
                // and out-of-order voice commands wait for their turn.
                if (event.command != state.current) {
                    state
                } else {
                    val ticked = state.ticked + event.command
                    if (ticked.size == ORDER.size) {
                        state.copy(ticked = ticked, phase = Phase.Finished)
                    } else {
                        state.copy(ticked = ticked)
                    }
                }
            }

            Event.Dismissed -> state.copy(phase = Phase.Dismissed)
        }
    }
}
