package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The guided first try's sheet state (spec onboarding.md, guided first try):
 * the three commands show at once, are done in order, and a line is ticked
 * only when its recognized voice command runs and the player confirms it. It
 * can be dismissed at any point and is never offered again once finished or
 * dismissed.
 */
class GuidedTryStateMachineTest {

    private fun state(vararg events: GuidedTryStateMachine.Event) =
        events.fold(GuidedTryStateMachine.initial()) { s, e -> GuidedTryStateMachine.reduce(s, e) }

    @Test
    fun `all three lines show at once, in order`() {
        assertEquals(
            listOf(
                GuidedTryStateMachine.Command.Pause,
                GuidedTryStateMachine.Command.Play,
                GuidedTryStateMachine.Command.SkipAhead,
            ),
            GuidedTryStateMachine.ORDER,
        )
        assertTrue(state().ticked.isEmpty())
        assertEquals(GuidedTryStateMachine.Phase.Showing, state().phase)
    }

    @Test
    fun `a confirmed command ticks its line`() {
        val s = state(GuidedTryStateMachine.Event.Confirmed(GuidedTryStateMachine.Command.Pause))
        assertEquals(setOf(GuidedTryStateMachine.Command.Pause), s.ticked)
        assertEquals(GuidedTryStateMachine.Phase.Showing, s.phase)
    }

    @Test
    fun `lines are done in order - a later command before its turn ticks nothing`() {
        val s = state(GuidedTryStateMachine.Event.Confirmed(GuidedTryStateMachine.Command.SkipAhead))
        assertTrue("skip is not the first line, so it ticks nothing", s.ticked.isEmpty())
    }

    @Test
    fun `the three commands finish in order`() {
        val s = state(
            GuidedTryStateMachine.Event.Confirmed(GuidedTryStateMachine.Command.Pause),
            GuidedTryStateMachine.Event.Confirmed(GuidedTryStateMachine.Command.Play),
            GuidedTryStateMachine.Event.Confirmed(GuidedTryStateMachine.Command.SkipAhead),
        )
        assertEquals(GuidedTryStateMachine.Phase.Finished, s.phase)
    }

    @Test
    fun `dismissing before all three are done spends the offer`() {
        val s = state(
            GuidedTryStateMachine.Event.Confirmed(GuidedTryStateMachine.Command.Pause),
            GuidedTryStateMachine.Event.Dismissed,
        )
        assertEquals(GuidedTryStateMachine.Phase.Dismissed, s.phase)
        assertFalse(s.ticked.contains(GuidedTryStateMachine.Command.Play))
    }

    @Test
    fun `events after a terminal phase change nothing`() {
        val finished = state(
            GuidedTryStateMachine.Event.Confirmed(GuidedTryStateMachine.Command.Pause),
            GuidedTryStateMachine.Event.Confirmed(GuidedTryStateMachine.Command.Play),
            GuidedTryStateMachine.Event.Confirmed(GuidedTryStateMachine.Command.SkipAhead),
        )
        assertEquals(finished, GuidedTryStateMachine.reduce(finished, GuidedTryStateMachine.Event.Dismissed))
        val dismissed = state(GuidedTryStateMachine.Event.Dismissed)
        assertEquals(dismissed, GuidedTryStateMachine.reduce(dismissed, GuidedTryStateMachine.Event.Confirmed(GuidedTryStateMachine.Command.Pause)))
    }
}
