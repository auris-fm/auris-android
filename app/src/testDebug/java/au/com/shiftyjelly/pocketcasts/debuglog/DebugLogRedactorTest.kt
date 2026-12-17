package au.com.shiftyjelly.pocketcasts.debuglog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DebugLogRedactorTest {

    @Test
    fun `a bearer credential is replaced`() {
        val out = DebugLogRedactor.redact("auth failed for Bearer eyJhbGciOiJIUzI1NiJ9.abc.def near timeout")
        assertFalse(out.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertTrue(out.contains("[REDACTED]"))
    }

    @Test
    fun `a jwt-shaped string without the bearer prefix is replaced`() {
        val out = DebugLogRedactor.redact("token=eyJhbGciOiJIUzUxMiIsInR5cCI6IkpXVCJ9.A_b4cD8eF6g_H8kLm2.eF6gH8iJ9kLm3nO4 expired")
        assertFalse(out.contains("eyJhbGciOiJIUzUxMiIsInR5cCI6IkpXVCJ9"))
        assertTrue(out.contains("[REDACTED]"))
    }

    @Test
    fun `an email address is replaced`() {
        val out = DebugLogRedactor.redact("user merlin@example.co.uk signed in from 10.0.0.1")
        assertFalse(out.contains("merlin@example.co.uk"))
        assertTrue(out.contains("10.0.0.1"))
    }

    @Test
    fun `ordinary dotted identifiers survive`() {
        val text = "au.com.shiftyjelly.pocketcasts.debuglog loaded version 1.2.3"
        assertEquals(text, DebugLogRedactor.redact(text))
    }
}
