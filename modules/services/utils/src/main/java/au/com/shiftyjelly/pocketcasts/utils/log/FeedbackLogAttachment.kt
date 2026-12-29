package au.com.shiftyjelly.pocketcasts.utils.log

import java.io.File
import java.io.RandomAccessFile
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Builds the log file a feedback report attaches (feedback-and-error-triage.md, What the apps
 * send): the newest 256 KiB of [LogBuffer]'s `debug.log` plus its rotated backup, each line cut
 * to 2 KiB, with bearer credentials, JWTs and email addresses replaced by [DebugLogRedactor].
 *
 * The attachment name carries only the platform, the app version and build, and the UTC time
 * to the minute: no user, install or device identifier.
 */
object FeedbackLogAttachment {

    const val MAX_BYTES = 256 * 1024
    const val MAX_LINE_BYTES = 2 * 1024

    private const val LOG_FILE_NAME = "debug.log"
    private const val BACKUP_FILE_NAME = "debug.log.1"

    private val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmm'Z'").withZone(ZoneOffset.UTC)

    /**
     * The redacted attachment content: the newest [MAX_BYTES] of `debug.log` and `debug.log.1`
     * (through the rotated backup when `debug.log` holds less), each line cut to
     * [MAX_LINE_BYTES]. Empty when there is no log yet.
     */
    fun read(logDir: File): ByteArray {
        // Only the reads hold the log buffer's lock, so a rotation cannot change the files
        // between their length check and the read; redaction runs outside it, where writes go on.
        val bytes = LogBuffer.locked {
            val newestTail = tail(File(logDir, LOG_FILE_NAME), MAX_BYTES)
            val backupTail = tail(File(logDir, BACKUP_FILE_NAME), MAX_BYTES - newestTail.size)
            // The backup is the older file, so its lines come first.
            backupTail + newestTail
        }
        if (bytes.isEmpty()) {
            return bytes
        }

        val lines = String(bytes, Charsets.UTF_8).split('\n')
        val redacted = lines.map { line -> DebugLogRedactor.redact(line).let(::cutToLineLimit) }
        // Redaction can grow a line ([REDACTED] is longer than a short email), so the byte budget
        // is applied again here, dropping the oldest lines and keeping the newest.
        return newestLinesWithin(redacted).toByteArray(Charsets.UTF_8)
    }

    private fun newestLinesWithin(lines: List<String>): String {
        val kept = ArrayDeque<String>()
        var used = 0
        for (line in lines.asReversed()) {
            val size = line.toByteArray(Charsets.UTF_8).size + if (kept.isEmpty()) 0 else 1
            if (used + size > MAX_BYTES) {
                break
            }
            kept.addFirst(line)
            used += size
        }
        return kept.joinToString("\n")
    }

    /** `android-1.0.0-9692-20261229T0315Z.log`: platform, version, build and UTC time to the minute. */
    fun fileName(platform: String, versionName: String, versionCode: Int, time: Instant): String {
        return "$platform-$versionName-$versionCode-${TIME_FORMAT.format(time)}.log"
    }

    /**
     * The last [maxBytes] of [file], starting at a line boundary when the file is longer than
     * that, so the first line of the chunk is complete. Empty when the file is missing or empty.
     */
    private fun tail(file: File, maxBytes: Int): ByteArray {
        if (maxBytes <= 0 || !file.isFile) return ByteArray(0)
        val length = file.length()
        if (length == 0L) return ByteArray(0)

        val start = (length - maxBytes).coerceAtLeast(0L)
        val size = (length - start).toInt()
        val chunk = ByteArray(size)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            raf.readFully(chunk)
        }
        if (start == 0L) return chunk

        // The chunk may begin mid-line (or mid-character): drop through the first newline.
        val newline = chunk.indexOf('\n'.code.toByte())
        return if (newline < 0) ByteArray(0) else chunk.copyOfRange(newline + 1, chunk.size)
    }

    /** Cuts [line] to at most [MAX_LINE_BYTES] UTF-8 bytes without splitting a character. */
    private fun cutToLineLimit(line: String): String {
        val bytes = line.toByteArray(Charsets.UTF_8)
        if (bytes.size <= MAX_LINE_BYTES) return line

        var end = MAX_LINE_BYTES
        // Back off continuation bytes (10xxxxxx) so the cut falls between characters.
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) {
            end--
        }
        return String(bytes, 0, end, Charsets.UTF_8)
    }
}
