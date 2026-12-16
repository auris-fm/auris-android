package au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics

import au.com.shiftyjelly.pocketcasts.utils.log.LogBuffer
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Reads the production writer's support-bundle buffer, without replacing its producer or sink. */
class LifecycleLogCapture : AutoCloseable {
    private val directory = Files.createTempDirectory("voice-lifecycle-").toFile()
    init {
        flush()
        LogBuffer.setup(directory.absolutePath)
    }
    fun lines(): List<String> {
        flush()
        return ByteArrayOutputStream().also(LogBuffer::output).toString(Charsets.UTF_8).lines().filter { it.contains("event=") }
    }
    override fun close() {
        flush()
        directory.deleteRecursively()
    }
    private fun flush() = runBlocking {
        withTimeout(3_000) { VoiceLifecycleDiagnostics.flushForTest() }
        // THE QUEUE CAN LOSE RECORDS. Its buffer is bounded (DROP_OLDEST), so under a backlog from
        // earlier suites — a cold, loaded agent — a line a test is waiting for can be evicted
        // before the writer ever sees it, and the wait then fails for evidence that was recorded
        // and discarded. Anything reading this capture must not have to guess which happened.
        val lost = VoiceLifecycleDiagnostics.droppedForTest()
        check(lost == 0L) {
            "diagnostics queue lost $lost record(s) before they reached LogBuffer; " +
                "any line this test was waiting for may have been evicted"
        }
    }
}
