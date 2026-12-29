package au.com.shiftyjelly.pocketcasts.utils.log

import java.io.File
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FeedbackLogAttachmentTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    private fun write(name: String, content: String): File = File(tempDir.root, name).also { it.writeText(content) }

    private fun read(): String = String(FeedbackLogAttachment.read(tempDir.root), Charsets.UTF_8)

    @Test
    fun `an empty log dir produces no attachment content`() {
        assertTrue(FeedbackLogAttachment.read(tempDir.root).isEmpty())
    }

    @Test
    fun `debug log lines are read and the rotated backup comes first`() {
        write("debug.log.1", "I 28/12 10:00:00.000 older line\n")
        write("debug.log", "I 29/12 10:00:00.000 newer line\n")

        val lines = read().lines().filter(String::isNotEmpty)
        assertEquals(
            listOf("I 28/12 10:00:00.000 older line", "I 29/12 10:00:00.000 newer line"),
            lines,
        )
    }

    @Test
    fun `the newest 256 KiB across both files is taken`() {
        fun line(prefix: Char, i: Int) = prefix + i.toString().padStart(99, '0')

        // The backup is 3000 lines of 101 bytes (older than the newest); debug.log is 2000 lines
        // of 101 bytes (202 000 bytes). The attachment takes all of debug.log and the newest
        // lines of the backup up to 256 KiB, starting at a whole line.
        write("debug.log.1", (0 until 3000).joinToString("\n") { line('B', it) } + "\n")
        write("debug.log", (0 until 2000).joinToString("\n") { line('N', it) } + "\n")

        val content = read()
        val lines = content.lines().filter(String::isNotEmpty)
        assertTrue(content.toByteArray().size <= FeedbackLogAttachment.MAX_BYTES)
        assertTrue(content.toByteArray().size > FeedbackLogAttachment.MAX_BYTES - 512)
        assertTrue(lines.all { it.length == 100 })
        assertEquals(line('N', 1999), lines.last())
        assertEquals(line('N', 0), lines[lines.size - 2000])
        assertTrue("a backup line starts the attachment", lines.first().startsWith("B"))
        assertTrue("backup lines fill the rest", lines.size in 2590..2600)
        assertFalse("the oldest backup lines are left out", content.contains(line('B', 0)))
    }

    @Test
    fun `a line longer than 2 KiB is cut to 2 KiB`() {
        write("debug.log", "short line\n" + "a".repeat(5_000) + "\nlast line\n")

        val lines = read().lines().filter(String::isNotEmpty)
        assertEquals("short line", lines[0])
        assertEquals(FeedbackLogAttachment.MAX_LINE_BYTES, lines[1].toByteArray().size)
        assertEquals("last line", lines[2])
    }

    @Test
    fun `a multi-byte character is not split by the 2 KiB cut`() {
        write("debug.log", "é".repeat(3_000) + "\n")

        val line = read().lines().first(String::isNotEmpty)
        assertTrue(line.toByteArray().size <= FeedbackLogAttachment.MAX_LINE_BYTES)
        assertEquals(line.length * 2, line.toByteArray().size)
        assertTrue(line.all { it == 'é' })
    }

    @Test
    fun `a bearer token, a jwt and an email address are replaced`() {
        val jwt = "eyJ" + "hbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.AbC_dEf-1234"
        write(
            "debug.log",
            "I 29/12 10:00:00.000 request with Bearer abcDEF123456 to merlin@example.com and $jwt\n",
        )

        val content = read()
        assertFalse(content.contains("abcDEF123456"))
        assertFalse(content.contains("merlin@example.com"))
        assertFalse(content.contains(jwt))
        assertTrue(content.contains("[REDACTED]"))
    }

    @Test
    fun `redaction that grows the text stays within the 256 KiB limit`() {
        // [REDACTED] is longer than the short email it replaces, so the cut is taken again after
        // redacting: the attachment never exceeds its budget, and the newest line survives.
        val line = "a@b.co " + "x".repeat(993)
        val raw = (0 until 261).joinToString("\n") { line } + "\n"
        assertTrue(raw.toByteArray().size <= FeedbackLogAttachment.MAX_BYTES)
        write("debug.log", raw)

        val content = read()

        assertTrue(
            "redacted attachment is ${content.toByteArray().size} bytes",
            content.toByteArray().size <= FeedbackLogAttachment.MAX_BYTES,
        )
        val lines = content.lines().filter(String::isNotEmpty)
        assertTrue(lines.first().startsWith("[REDACTED] "))
        assertTrue(lines.last().startsWith("[REDACTED] "))
    }

    @Test
    fun `the file name holds platform, version, build and the UTC time to the minute`() {
        val name = FeedbackLogAttachment.fileName(
            platform = "android",
            versionName = "1.0.0",
            versionCode = 9692,
            time = Instant.parse("2026-12-29T03:15:42Z"),
        )
        assertEquals("android-1.0.0-9692-20261229T0315Z.log", name)
    }
}
