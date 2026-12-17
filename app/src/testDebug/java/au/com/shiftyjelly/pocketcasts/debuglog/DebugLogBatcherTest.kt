package au.com.shiftyjelly.pocketcasts.debuglog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DebugLogBatcherTest {

    private val fields = DebugLogBatchFields("install", "android", "1.0", "42", "abc1234", dropped = 0)

    private fun line(message: String, requestId: String? = null, cut: Boolean = false) =
        DebugLogLine(ts = 1_000L, level = "info", tag = "VoicePipeline", message = message, requestId = requestId, cut = cut)

    @Test
    fun `a line over 2 KiB is cut and marked`() {
        val cut = DebugLogBatcher.cut(line("x".repeat(3_000)))
        assertEquals(2 * 1024, cut.message.length)
        assertTrue(cut.cut)
    }

    @Test
    fun `a line within the limit is untouched`() {
        val same = DebugLogBatcher.cut(line("short"))
        assertEquals("short", same.message)
        assertFalse(same.cut)
    }

    @Test
    fun `the batch body carries every field`() {
        val body = DebugLogBatcher.serialise(fields.copy(dropped = 7), listOf(line("hello", requestId = "req-1")))!!
        assertTrue(body.contains("\"install_id\":\"install\""))
        assertTrue(body.contains("\"platform\":\"android\""))
        assertTrue(body.contains("\"app_version\":\"1.0\""))
        assertTrue(body.contains("\"build\":\"42\""))
        assertTrue(body.contains("\"commit\":\"abc1234\""))
        assertTrue(body.contains("\"dropped\":7"))
        assertTrue(body.contains("\"request_id\":\"req-1\""))
    }

    @Test
    fun `a line without a request id carries none`() {
        val body = DebugLogBatcher.serialise(fields, listOf(line("hello")))!!
        assertFalse(body.contains("request_id"))
    }

    @Test
    fun `batches respect the line limit`() {
        val lines = (1..450).map { line("l$it") }
        val batches = DebugLogBatcher.batches(fields, lines)
        assertEquals(3, batches.size)
        assertTrue(batches.all { it.contains("\"lines\":[") })
    }

    @Test
    fun `batches respect the byte limit`() {
        val lines = (1..2_000).map { line("y".repeat(2_000)) }
        val batches = DebugLogBatcher.batches(fields, lines)
        assertTrue(batches.isNotEmpty())
        assertTrue(batches.all { it.toByteArray(Charsets.UTF_8).size <= DebugLogBatcher.MAX_BATCH_BYTES })
    }

    @Test
    fun `redaction happens before serialisation`() {
        val batches = DebugLogBatcher.batches(fields, listOf(line("from a@example.com via Bearer secrettoken123")))
        assertTrue(batches.single().contains("[REDACTED]"))
        assertFalse(batches.single().contains("a@example.com"))
    }

    @Test
    fun `json escaping survives quotes and newlines`() {
        val body = DebugLogBatcher.serialise(fields, listOf(line("said \"hi\"\nnewline\ttab")))!!
        assertTrue(body.contains("said \\\"hi\\\"\\nnewline\\ttab"))
        assertNull(null)
    }
}
