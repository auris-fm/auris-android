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
    fun aTailNoLineHasReportedYet_alsoFails() {
        val message = captureFailureFor(
            listOf("I 16/12 event=Turn reason=TurnFeedbackRendered dropped_before=0"),
            pending = 3,
        ).orEmpty()
        assertTrue(
            "losses not yet on a line must count too: $message",
            message.contains("lost 3 record") && message.contains("not yet reported"),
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

    @Test
    fun theWait_checksForLoss_beforeItGivesUpOnTheLine() {
        // Real loss, not an injected sentinel: fill the bounded queue so records are evicted, then
        // wait for a line that was never recorded. The right answer names the loss; the wrong one
        // reports a missing line and sends the reader after a timing bug.
        LifecycleLogCapture().use { capture ->
            // 400 sends against 128 slots: eviction is certain, so the failure below is fast rather
            // than a slow crawl to the wait's guard.
            repeat(400) { i ->
                VoiceLifecycleDiagnostics.record(
                    VoiceLifecycleDiagnostics.Event(
                        kind = VoiceLifecycleDiagnostics.Kind.Turn,
                        reason = VoiceLifecycleDiagnostics.Reason.TurnEnded,
                        source = VoiceLifecycleDiagnostics.Source.Cloud,
                        owner = i.toLong(),
                    ),
                )
            }
            // The loss must be visible BEFORE the wait can run out of time: assert that first, so a
            // regression here is a fast, readable failure rather than a 120-second death.
            val lossNow = runCatching { capture.assertNothingWasLost() }.exceptionOrNull()?.message.orEmpty()
            assertTrue("the flood must have evicted records: $lossNow", lossNow.contains("lost"))
            val message = runCatching {
                capture.awaitLine({ it.contains("a line that was never recorded") }, "an absent line")
            }.exceptionOrNull()?.message.orEmpty()
            assertTrue("the wait must blame the queue, not the missing line: $message", message.contains("lost"))
        }
    }

    /** Runs the capture's own accounting over a line list, without touching the shared log. */
    private fun captureFailureFor(lines: List<String>, pending: Long = 0): String? =
        runCatching { LifecycleLogCapture.checkNothingWasLost(lines, pending) }.exceptionOrNull()?.message
}
