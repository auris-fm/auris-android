package au.com.shiftyjelly.pocketcasts.voicecontrol.download

/**
 * The guided first try's screen state (spec onboarding.md, guided first try):
 * it shows the phrase, waits until earbuds or a headset are connected,
 * listens, and confirms when it works. It can be dismissed and is offered
 * once.
 */
object GuidedTryStateMachine {

    enum class Phase {
        /** The phrase is shown; waiting for earbuds or a headset. */
        WaitingForHeadset,

        /** A headset is connected; one listening session is running. */
        Listening,

        /** The command was heard; the try worked. */
        Confirmed,

        /** The user dismissed the try; the offer is spent. */
        Dismissed,
    }

    sealed interface Event {
        data object HeadsetConnected : Event
        data object CommandMatched : Event
        data object CommandMissed : Event
        data object Dismissed : Event
    }

    data class State(val phase: Phase = Phase.WaitingForHeadset)

    fun initial(): State = State()

    fun reduce(state: State, event: Event): State = when (event) {
        Event.HeadsetConnected ->
            if (state.phase == Phase.WaitingForHeadset) state.copy(phase = Phase.Listening) else state
        Event.CommandMatched ->
            if (state.phase == Phase.Listening) state.copy(phase = Phase.Confirmed) else state
        Event.CommandMissed ->
            if (state.phase == Phase.Listening) state else state
        Event.Dismissed ->
            if (state.phase != Phase.Confirmed) state.copy(phase = Phase.Dismissed) else state
    }
}
