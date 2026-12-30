package au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics

import au.com.shiftyjelly.pocketcasts.utils.log.LogBuffer
import au.com.shiftyjelly.pocketcasts.voicecontrol.service.WEDGE_GUARD_MS
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Reads the production writer's support-bundle buffer, without replacing its producer or sink. */
class LifecycleLogCapture(
    /**
     * The wait's deadline. A parameter only because the expiry path is otherwise unreachable: a
     * test would have to spend the real 120s to get there. `0` makes `withTimeoutOrNull` return
     * immediately, before the loop runs, so execution lands on exactly the same expiry branch that
     * ships — not a re-implementation of it.
     */
    private val awaitDeadlineMs: Long = AWAIT_GUARD_MS,
) : AutoCloseable {
    private val directory = Files.createTempDirectory("voice-lifecycle-").toFile()
    init {
        flush()
        LogBuffer.setup(directory.absolutePath)
    }
    fun lines(): List<String> {
        flush()
        return ByteArrayOutputStream().also(LogBuffer::output).toString(Charsets.UTF_8)
            .lines().filter { it.contains("event=") }
    }

    /**
     * Fails when the queue discarded a record, for tests that WAIT for a specific line.
     *
     * A test that reads the capture to assert on losses itself must not call this: overflow is
     * exactly what it is examining. Waiting is the case where a lost record is invisible — the
     * awaited line simply never appears, and the wait, not the loss, takes the blame.
     */
    fun assertNothingWasLost() {
        checkNothingWasLost(lines(), VoiceLifecycleDiagnostics.unreportedDropsForTest())
    }

    /**
     * Waits for a captured line, and fails saying what was seen if it never arrives.
     *
     * Every wait on a capture must go through here. The loop is needed because some awaited
     * records are written by a coroutine the test releases mid-test, so no single flush after the
     * call under test can guarantee them; each iteration passes through the write barrier, so it
     * is not blind spinning. The loss check runs first, because an awaited line that was EVICTED
     * would otherwise look exactly like a line that was never recorded, and the wait would take
     * the blame for it. The deadline guards against waiting forever, not against a slow machine.
     *
     * BLOCKS the calling thread. Do not call it from a test-dispatcher coroutine that is itself
     * supposed to produce the line: the blocked thread is the one that would run it, so the wait
     * can only end at the deadline.
     */
    fun awaitLine(predicate: (String) -> Boolean, description: String): String = runBlocking {
        val found: String? = withTimeoutOrNull(awaitDeadlineMs) {
            var found: String? = null
            while (found == null) {
                assertNothingWasLost()
                found = lines().firstOrNull(predicate)
                if (found == null) delay(100)
            }
            found
        }
        if (found == null) {
            // THE LAST POLL INTERVAL IS CHECKED BEFORE THE ABSENCE IS BLAMED. The loop checks loss
            // before each look, but a record can be evicted after the final look and before this
            // point — and that record may be the one being awaited. Reporting it as "not seen"
            // would name the wait for a loss, which is the mistake this whole guard exists to
            // avoid.
            //
            // NOT wrapped in a timeout: `assertNothingWasLost()` does not suspend, so a timeout
            // around it could not interrupt it — it would only look like a bound. The flush inside
            // it already carries its own 3s cap.
            assertNothingWasLost()
            // The lines are read again so the failure shows what did arrive.
            val seen = lines().joinToString("\n")
            throw AssertionError("$description not seen within the wait; captured:\n$seen")
        }
        found
    }

    override fun close() {
        flush()
        directory.deleteRecursively()
    }

    // Hang guard like the rest of the waits here: the flush is a condition (the writer drains the
    // queue), so its bound is the shared ceiling rather than a fixed three seconds a loaded host
    // could starve.
    private fun flush() = runBlocking { withTimeout(WEDGE_GUARD_MS) { VoiceLifecycleDiagnostics.flushForTest() } }

    companion object {
        private const val AWAIT_GUARD_MS = WEDGE_GUARD_MS

        val DROPPED_BEFORE = Regex("""dropped_before=(\d+)""")

        /**
         * The queue behind the writer is bounded (DROP_OLDEST) and shared by the whole test JVM, so
         * a backlog from earlier suites — a cold, loaded agent — can evict a record before the
         * writer ever sees it. The writer reports every such loss as `dropped_before=N` on the next
         * line it does write, and zeroes the counter as it does, so the written line is the only
         * place that loss survives. A caller must never be handed a capture that silently lost
         * records: the line it is waiting for may be one of them, and that reads as "the event
         * never happened".
         */
        fun checkNothingWasLost(lines: List<String>, pending: Long) {
            val lost = lines.sumOf { DROPPED_BEFORE.find(it)?.groupValues?.get(1)?.toLongOrNull() ?: 0L }
            if (lost == 0L && pending == 0L) return
            check(false) {
                "the diagnostics queue lost ${lost + pending} record(s) before they could be read" +
                    (if (pending > 0) " ($pending not yet reported on a line)" else "") +
                    "; a line this test is waiting for may be among them. The loss may predate " +
                    "this capture — the queue is shared by the whole test JVM, so an earlier " +
                    "suite can be the source."
            }
        }
    }
}
