package au.com.shiftyjelly.pocketcasts.debuglog

/**
 * Turns queued lines into wire batches (docs/specs/debug-log-upload.md): a line over
 * [MAX_LINE_CHARS] characters is cut and marked, a batch holds at most [MAX_LINES] lines
 * and at most [MAX_BATCH_BYTES] serialised, and an overflow becomes the next batch.
 */
object DebugLogBatcher {

    const val MAX_LINES = 200
    const val MAX_BATCH_BYTES = 128 * 1024
    const val MAX_LINE_CHARS = 2 * 1024

    fun cut(line: DebugLogLine): DebugLogLine {
        if (line.message.length <= MAX_LINE_CHARS) return line
        return line.copy(message = line.message.take(MAX_LINE_CHARS), cut = true)
    }

    /** One batch's JSON body, or null when the lines would carry no usable content. */
    fun serialise(
        batchFields: DebugLogBatchFields,
        lines: List<DebugLogLine>,
    ): String? {
        if (lines.isEmpty()) return null
        val body = StringBuilder()
        body.append('{')
        body.append("\"install_id\":").append(jsonString(batchFields.installId)).append(',')
        body.append("\"platform\":").append(jsonString(batchFields.platform)).append(',')
        body.append("\"app_version\":").append(jsonString(batchFields.appVersion)).append(',')
        body.append("\"build\":").append(jsonString(batchFields.build)).append(',')
        body.append("\"commit\":").append(jsonString(batchFields.commit)).append(',')
        body.append("\"dropped\":").append(batchFields.dropped).append(',')
        body.append("\"lines\":[")
        lines.forEachIndexed { index, line ->
            if (index > 0) body.append(',')
            body.append('{')
            body.append("\"ts\":").append(line.ts).append(',')
            body.append("\"level\":").append(jsonString(line.level)).append(',')
            body.append("\"tag\":").append(jsonString(line.tag)).append(',')
            body.append("\"message\":").append(jsonString(line.message))
            line.requestId?.let {
                body.append(",\"request_id\":").append(jsonString(it))
            }
            if (line.cut) body.append(",\"cut\":true")
            body.append('}')
        }
        body.append("]}")
        return body.toString()
    }

    /**
     * Splits [lines] (already cut, oldest first) into batches that each stay within the line
     * and byte limits. A single line that alone cannot fit is still sent alone — its own
     * oversize answers 400 on the server and is dropped there, but one poison line must not
     * strand every other line behind it.
     */
    fun batches(batchFields: DebugLogBatchFields, rawLines: List<DebugLogLine>): List<String> {
        // Redaction runs here, on the sender's thread, before anything is serialised.
        val lines = rawLines.map { it.copy(message = DebugLogRedactor.redact(it.message)) }
        val out = mutableListOf<String>()
        var current = mutableListOf<DebugLogLine>()
        var currentBytes = fixedBytes(batchFields)
        fun flush() {
            serialise(batchFields, current)?.let(out::add)
            current = mutableListOf()
            currentBytes = fixedBytes(batchFields)
        }
        for (raw in lines) {
            val line = cut(raw)
            val lineBytes = utf8Length(jsonString(line.message)) + OVERHEAD_PER_LINE
            if (current.size >= MAX_LINES || currentBytes + lineBytes > MAX_BATCH_BYTES) {
                flush()
            }
            current.add(line)
            currentBytes += lineBytes
        }
        flush()
        return out
    }

    private fun fixedBytes(fields: DebugLogBatchFields): Int =
        utf8Length(serialise(fields, emptyList()) ?: "{}")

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

    /** Per-line JSON scaffolding beyond the message itself (keys, ts, level, tag, braces). */
    private const val OVERHEAD_PER_LINE = 96
}

data class DebugLogBatchFields(
    val installId: String,
    val platform: String,
    val appVersion: String,
    val build: String,
    val commit: String,
    val dropped: Long,
)
