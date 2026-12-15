package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The guided first try's screen state (spec onboarding.md, guided first try):
 * it shows the phrase, waits until earbuds or a headset are connected,
 * listens, and confirms when it works. It can be dismissed.
 */
class GuidedTryStateMachineTest {

    private fun state(vararg events: GuidedTryStateMachine.Event) =
        events.fold(GuidedTryStateMachine.initial()) { s, e -> GuidedTryStateMachine.reduce(s, e) }

    @Test
    fun `starts waiting for a headset`() {
        assertEquals(GuidedTryStateMachine.Phase.WaitingForHeadset, state().phase)
    }

    @Test
    fun `headset connected starts listening`() {
        val s = state(GuidedTryStateMachine.Event.HeadsetConnected)
        assertEquals(GuidedTryStateMachine.Phase.Listening, s.phase)
    }

    @Test
    fun `a matched command confirms the try`() {
        val s = state(
            GuidedTryStateMachine.Event.HeadsetConnected,
            GuidedTryStateMachine.Event.CommandMatched,
        )
        assertEquals(GuidedTryStateMachine.Phase.Confirmed, s.phase)
    }

    @Test
    fun `an unmatched command listens again`() {
        val s = state(
            GuidedTryStateMachine.Event.HeadsetConnected,
            GuidedTryStateMachine.Event.CommandMissed,
        )
        assertEquals(GuidedTryStateMachine.Phase.Listening, s.phase)
    }

    @Test
    fun `nothing follows a confirmation`() {
        val s = state(
            GuidedTryStateMachine.Event.HeadsetConnected,
            GuidedTryStateMachine.Event.CommandMatched,
            GuidedTryStateMachine.Event.CommandMatched,
        )
        assertEquals(GuidedTryStateMachine.Phase.Confirmed, s.phase)
    }

    @Test
    fun `dismiss is tracked so the offer is spent`() {
        val s = state(GuidedTryStateMachine.Event.Dismissed)
        assertEquals(GuidedTryStateMachine.Phase.Dismissed, s.phase)
    }
}
