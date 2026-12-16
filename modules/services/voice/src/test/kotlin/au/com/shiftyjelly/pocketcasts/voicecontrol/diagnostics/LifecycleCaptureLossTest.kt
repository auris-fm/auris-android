package au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The capture must fail loudly when the queue behind the writer discarded a record, otherwise a
 * test waiting for that record fails as "missing" and sends whoever reads it hunting a timing bug.
 *
 * The check reads what the writer already writes down — `dropped_before=N` on the next line — so
 * these need no injection and leave nothing behind: line lists in, verdict out.
 */
class LifecycleCaptureLossTest {
    @Test
    fun aReportedLoss_failsTheCapture_andNamesTheCount() {
        val message = captureFailureFor(
            listOf(
                "I 16/12 event=Turn reason=TurnFeedbackDropped request_id=- dropped_before=2",
                "I 16/12 event=Turn reason=TurnFeedbackRendered request_id=- dropped_before=0",
            ),
        ).orEmpty()
        assertTrue(
            "the capture must blame the queue, not the event: $message",
            message.contains("lost 2 record") && message.contains("may predate this capture"),
        )
    }

    @Test
    fun aCleanCapture_passes() {
        assertEquals(
            "a capture with nothing lost must not fail",
            null,
            captureFailureFor(listOf("I 16/12 event=Turn reason=TurnFeedbackRendered dropped_before=0")),
        )
    }

    /** Runs the capture's own accounting over a line list, without touching the shared log. */
    private fun captureFailureFor(lines: List<String>): String? =
        runCatching { LifecycleLogCapture.checkNothingWasLost(lines) }.exceptionOrNull()?.message
}
