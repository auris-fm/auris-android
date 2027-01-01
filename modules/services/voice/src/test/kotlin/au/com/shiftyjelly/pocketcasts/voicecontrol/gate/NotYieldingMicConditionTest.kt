package au.com.shiftyjelly.pocketcasts.voicecontrol.gate

import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlRuleState
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.MicYieldRequest
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotYieldingMicCondition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Task: while the Help & feedback page is open the voice microphone must be released so the
 * keyboard's voice input can use it, and reacquired on leaving the page — through the same
 * gate path the other conflicts (a call, a cast, another app playing) already use, so the
 * service stops and restarts by the machinery it already has. The page's open state drives
 * [MicYieldRequest]; [NotYieldingMicCondition] turns that into a gate block.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class NotYieldingMicConditionTest {

    @Test
    fun `an open help and feedback page blocks listening`() = runTest {
        val request = MicYieldRequest()
        val condition = NotYieldingMicCondition(request, CoroutineScope(UnconfinedTestDispatcher(testScheduler)))

        request.setOpen(true)
        advanceUntilIdle()
        assertEquals(VoiceControlRuleState.Blocked("NotYieldingMic"), condition.state.value)
    }

    @Test
    fun `leaving the page re-allows listening`() = runTest {
        val request = MicYieldRequest()
        val condition = NotYieldingMicCondition(request, CoroutineScope(UnconfinedTestDispatcher(testScheduler)))
        request.setOpen(true)
        advanceUntilIdle()
        assertEquals(VoiceControlRuleState.Blocked("NotYieldingMic"), condition.state.value)

        request.setOpen(false)
        advanceUntilIdle()
        assertEquals(VoiceControlRuleState.Allowed, condition.state.value)
    }

    @Test
    fun `the condition starts allowed when no page is open`() = runTest {
        val condition = NotYieldingMicCondition(MicYieldRequest(), CoroutineScope(UnconfinedTestDispatcher(testScheduler)))
        assertEquals(VoiceControlRuleState.Allowed, condition.state.value)
    }
}
