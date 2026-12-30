package au.com.shiftyjelly.pocketcasts.debuglog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DebugLogBatcherTest {

    private val fields = DebugLogBatchFields("install", "android", "1.0", "42", "abc1234", dropped = 0)

    private fun line(message: String, requestId: String? = null, cut: Boolean = false) = DebugLogLine(ts = 1_000L, level = "info", tag = "VoicePipeline", message = message, requestId = requestId, cut = cut)

    @Test
    fun `a line over 2 KiB of UTF-8 bytes is cut and marked`() {
        val cut = DebugLogBatcher.cut(line("x".repeat(3_000)))
        assertTrue(cut.message.toByteArray(Charsets.UTF_8).size <= DebugLogBatcher.MAX_LINE_BYTES)
        assertTrue(cut.cut)
    }

    @Test
    fun `the cut lands on UTF-8 bytes, not characters`() {
        // e: one character, 4 bytes: 600 characters = 2400 bytes, over the 2048-byte cut.
        val cut = DebugLogBatcher.cut(line("\uD83D\uDE00".repeat(600)))
        assertTrue(cut.message.toByteArray(Charsets.UTF_8).size <= DebugLogBatcher.MAX_LINE_BYTES)
        // 2048 bytes / 4 bytes per emoji; length counts the surrogate pair as two chars.
        assertEquals(1024, cut.message.length)
        // No lone surrogate: the last char must survive as a full character.
        assertFalse(Character.isHighSurrogate(cut.message.last()))
    }

    @Test
    fun `ts is an ISO 8601 UTC string with milliseconds`() {
        val body = DebugLogBatcher.serialise(fields, listOf(line("hello", requestId = null)))!!
        assertTrue(body.contains("\"ts\":\"1970-01-01T00:00:01.000Z\""))
        // The Worker requires all four of these to be JSON strings.
        assertFalse(body.contains("\"ts\":1970"))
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
    fun `the first batch respects the line limit`() {
        val lines = (1..450).map { line("l$it") }
        val (body, taken) = DebugLogBatcher.firstBatch(fields, lines)
        assertEquals(DebugLogBatcher.MAX_LINES, taken)
        assertTrue(body.toByteArray(Charsets.UTF_8).size <= DebugLogBatcher.MAX_BATCH_BYTES)
        assertTrue(body.contains("\"message\":\"l200\""))
        assertFalse(body.contains("\"message\":\"l201\""))
    }

    @Test
    fun `the first batch respects the measured byte limit`() {
        // Estimates by message length undershoot: these lines carry a request_id and a cut
        // marker, ~120 bytes of scaffolding per line, so 200 of them overshoot 128 KiB when
        // measured — the old estimate-based batching produced one oversized batch here.
        val lines = (1..200).map {
            DebugLogLine(1_000L, "info", "T", "y".repeat(2_000), "request-id-$it", cut = true)
        }
        val (body, taken) = DebugLogBatcher.firstBatch(fields, lines)
        assertTrue(body.toByteArray(Charsets.UTF_8).size <= DebugLogBatcher.MAX_BATCH_BYTES)
        assertTrue(taken < 200)
    }

    @Test
    fun `the dropped count rides the batch`() {
        val lines = (1..450).map { line("l$it") }
        val (body, _) = DebugLogBatcher.firstBatch(fields.copy(dropped = 9), lines)
        assertTrue(body.contains("\"dropped\":9"))
    }

    @Test
    fun `the split lands exactly at the byte limit, commas counted`() {
        // Size the lines so the boundary decision depends on the commas between lines:
        // with the commas dropped from the running total, 200 such lines would fit at
        // up to 198 bytes over the limit and the Worker would answer 413.
        val oneLine = DebugLogBatcher.serialise(fields, listOf(line("")))!!.length
        val twoLines = DebugLogBatcher.serialise(fields, listOf(line(""), line("")))!!.length
        val lineLen = twoLines - oneLine - 1 // the comma between them
        val emptyLen = oneLine - lineLen - 2 // [json] -> []
        // 199 commas, 200 line lengths.
        val messageBytes =
            (DebugLogBatcher.MAX_BATCH_BYTES - emptyLen - 199 - 200 * lineLen) / 200 + 1
        val lines = (1..400).map { line("y".repeat(messageBytes)) }
        val (body, taken) = DebugLogBatcher.firstBatch(fields, lines)
        // The commas decide the split: the batch takes exactly the lines that keep the
        // real body within 128 KiB, and the boundary test fails if the running total
        // drops the commas (200 such lines would sit ~198 bytes over the limit).
        assertEquals(199, taken)
        assertTrue(body.toByteArray(Charsets.UTF_8).size <= DebugLogBatcher.MAX_BATCH_BYTES)
    }

    @Test
    fun `redaction happens before serialisation`() {
        val (body, _) = DebugLogBatcher.firstBatch(fields, listOf(line("from a@example.com via Bearer secrettoken123")))
        assertTrue(body.contains("[REDACTED]"))
        assertFalse(body.contains("a@example.com"))
    }

    @Test
    fun `json escaping survives quotes and newlines`() {
        val body = DebugLogBatcher.serialise(fields, listOf(line("said \"hi\"\nnewline\ttab")))!!
        assertTrue(body.contains("said \\\"hi\\\"\\nnewline\\ttab"))
        assertNull(null)
    }
}
