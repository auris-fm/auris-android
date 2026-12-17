package au.com.shiftyjelly.pocketcasts.debuglog

import org.junit.Assert.assertEquals
import org.junit.Test

class DebugLogSendPolicyTest {

    @Test
    fun `a 2xx is accepted`() {
        assertEquals(DebugLogSendDecision.ACCEPTED, DebugLogSendPolicy.decide(204))
    }

    @Test
    fun `no answer at all is transient`() {
        assertEquals(DebugLogSendDecision.RETRY, DebugLogSendPolicy.decide(null))
    }

    @Test
    fun `a 5xx is transient`() {
        assertEquals(DebugLogSendDecision.RETRY, DebugLogSendPolicy.decide(503))
    }

    @Test
    fun `a 4xx is dropped`() {
        assertEquals(DebugLogSendDecision.DROP, DebugLogSendPolicy.decide(400))
        assertEquals(DebugLogSendDecision.DROP, DebugLogSendPolicy.decide(413))
    }

    @Test
    fun `a 401 refreshes and retries`() {
        assertEquals(DebugLogSendDecision.REFRESH_AND_RETRY, DebugLogSendPolicy.decide(401))
    }
}
