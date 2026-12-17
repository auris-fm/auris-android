package au.com.shiftyjelly.pocketcasts.debuglog

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Turns queued lines into wire batches (docs/specs/debug-log-upload.md): a line over
 * [MAX_LINE_BYTES] UTF-8 bytes is cut at a character boundary and marked, a batch holds at
 * most [MAX_LINES] lines and at most [MAX_BATCH_BYTES] serialised bytes (measured, not
 * estimated), and an overflow becomes the next batch. `ts` is an ISO 8601 UTC string with
 * milliseconds — the Worker requires it to be a string, and iOS sends the same shape.
 */
object DebugLogBatcher {

    const val MAX_LINES = 200
    const val MAX_BATCH_BYTES = 128 * 1024
    const val MAX_LINE_BYTES = 2 * 1024

    fun cut(line: DebugLogLine): DebugLogLine {
        val m = line.message
        var i = 0
        var bytes = 0
        while (i < m.length) {
            val cp = m.codePointAt(i)
            val w = utf8Width(cp)
            if (bytes + w > MAX_LINE_BYTES) break
            bytes += w
            i += Character.charCount(cp)
        }
        return if (i == m.length) line else line.copy(message = m.substring(0, i), cut = true)
    }

    /** One batch's JSON body, or null when the lines would carry no usable content. */
    fun serialise(
        batchFields: DebugLogBatchFields,
        lines: List<DebugLogLine>,
    ): String? {
        if (lines.isEmpty()) return null
        val body = StringBuilder(fixedPrefix(batchFields))
        lines.forEachIndexed { index, line ->
            if (index > 0) body.append(',')
            body.append(lineJson(line))
        }
        body.append("]}")
        return body.toString()
    }

    /** Everything up to and including `"lines":[` — the per-batch fixed cost. */
    private fun fixedPrefix(batchFields: DebugLogBatchFields): String {
        val body = StringBuilder()
        body.append('{')
        body.append("\"install_id\":").append(jsonString(batchFields.installId)).append(',')
        body.append("\"platform\":").append(jsonString(batchFields.platform)).append(',')
        body.append("\"app_version\":").append(jsonString(batchFields.appVersion)).append(',')
        body.append("\"build\":").append(jsonString(batchFields.build)).append(',')
        body.append("\"commit\":").append(jsonString(batchFields.commit)).append(',')
        body.append("\"dropped\":").append(batchFields.dropped).append(',')
        body.append("\"lines\":[")
        return body.toString()
    }

    /**
     * Splits [lines] (already cut, oldest first) into batches that each stay within the line
     * and byte limits. A single line that alone cannot fit is still sent alone — its own
     * oversize answers 400 on the server and is dropped there, but one poison line must not
     * strand every other line behind it.
     */
    fun batches(batchFields: DebugLogBatchFields, rawLines: List<DebugLogLine>): List<String> {
        val redacted = rawLines.map { it.copy(message = DebugLogRedactor.redact(it.message)) }
        val counts = batchLineCounts(batchFields, rawLines)
        val out = mutableListOf<String>()
        var start = 0
        counts.forEachIndexed { index, count ->
            val slice = redacted.subList(start, start + count).map { cut(it) }
            // The queue's dropped count rides the first batch; the rest carry zero.
            out.add(serialise(batchFields.copy(dropped = if (index == 0) batchFields.dropped else 0), slice)!!)
            start += count
        }
        return out
    }

    /**
     * The number of lines in each batch the drain would produce. The uploader sends one
     * batch per tick and leaves the rest queued, so it slices the drained lines by these
     * counts instead of holding every body in memory.
     */
    fun batchLineCounts(batchFields: DebugLogBatchFields, rawLines: List<DebugLogLine>): List<Int> {
        // Redaction happens before any size is measured.
        val lines = rawLines.map { it.copy(message = DebugLogRedactor.redact(it.message)) }
        val counts = mutableListOf<Int>()
        var current = 0
        var currentLineBytes = 0
        val emptyBodyBytes = utf8Length(fixedPrefix(batchFields) + "]}")
        val it = lines.listIterator()
        while (it.hasNext()) {
            val lineJson = lineJson(cut(it.next()))
            val joinBytes = if (current == 0) 0 else 1
            val candidateBytes = emptyBodyBytes + currentLineBytes + joinBytes + utf8Length(lineJson)
            if (current > 0 && (current >= MAX_LINES || candidateBytes > MAX_BATCH_BYTES)) {
                counts.add(current)
                current = 0
                currentLineBytes = 0
                it.previous()
            } else {
                current += 1
                currentLineBytes += joinBytes + utf8Length(lineJson)
            }
        }
        if (current > 0) counts.add(current)
        return counts
    }

    /** One line's JSON object, exactly as serialise() emits it. */
    private fun lineJson(line: DebugLogLine): String {
        val body = StringBuilder()
        body.append('{')
        body.append("\"ts\":").append(jsonString(isoTs(line.ts))).append(',')
        body.append("\"level\":").append(jsonString(line.level)).append(',')
        body.append("\"tag\":").append(jsonString(line.tag)).append(',')
        body.append("\"message\":").append(jsonString(line.message))
        line.requestId?.let {
            body.append(",\"request_id\":").append(jsonString(it))
        }
        if (line.cut) body.append(",\"cut\":true")
        body.append('}')
        return body.toString()
    }

    private fun utf8Length(s: String): Int = s.toByteArray(Charsets.UTF_8).size

    private fun jsonString(s: String): String {
        val out = StringBuilder(s.length + 2)
        out.append('"')
        for (ch in s) {
            when {
                ch == '"' -> out.append("\\\"")
                ch == '\\' -> out.append("\\\\")
                ch == '\n' -> out.append("\\n")
                ch == '\r' -> out.append("\\r")
                ch == '\t' -> out.append("\\t")
                ch < ' ' -> out.append("\\u%04x".format(ch.code))
                else -> out.append(ch)
            }
        }
        out.append('"')
        return out.toString()
    }

    private fun utf8Width(cp: Int): Int = when {
        cp < 0x80 -> 1
        cp < 0x800 -> 2
        cp < 0x10000 -> 3
        else -> 4
    }

    /** ISO 8601, UTC, always milliseconds — the wire shape iOS and Android share. */
    private fun isoTs(epochMs: Long): String =
        TS_FORMAT.format(Instant.ofEpochMilli(epochMs).atZone(ZoneOffset.UTC))

    private val TS_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
}

data class DebugLogBatchFields(
    val installId: String,
    val platform: String,
    val appVersion: String,
    val build: String,
    val commit: String,
    val dropped: Long,
)
