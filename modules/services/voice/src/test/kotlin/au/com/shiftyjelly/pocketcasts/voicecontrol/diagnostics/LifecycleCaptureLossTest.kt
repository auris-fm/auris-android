package au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics

import au.com.shiftyjelly.pocketcasts.voicecontrol.service.WEDGE_GUARD_MS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The capture must fail loudly when the queue behind the writer discarded a record, otherwise a
 * test waiting for that record fails as "missing" and sends whoever reads it hunting a timing bug.
 *
 * The check reads what the writer already writes down — `dropped_before=N` on the next line — so
 * these need no injection and leave nothing behind: line lists in, verdict out.
 *
 * Robolectric, not plain JUnit: a plain class leaves `SystemClock.elapsedRealtime()` and
 * `Process.myPid()` unmocked, so `record()` throws while building its line and every call lands in
 * the catch. Loss would then count exceptions rather than evictions, and the flood control below
 * would pass without ever filling the queue.
 */
@RunWith(RobolectricTestRunner::class)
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
        LifecycleLogCapture().use { capture ->
            // PROOF THAT THE QUEUE FILLED, not that record() threw: the writer must have written
            // lines carrying dropped_before, which only happens when records are really enqueued
            // and really evicted. Under plain JUnit every call throws instead and no line is ever
            // written, so this assertion is what separates the two, and it is why this class is
            // Robolectric.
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
            val written = capture.lines()
            assertTrue(
                "the queue must actually fill and evict: no line reported a loss\n" +
                    written.joinToString("\n"),
                written.any { Regex("dropped_before=([1-9][0-9]*)").containsMatchIn(it) },
            )
            val message = runCatching {
                capture.awaitLine({ it.contains("a line that was never recorded") }, "an absent line")
            }.exceptionOrNull()?.message.orEmpty()
            assertTrue("the wait must blame the queue, not the missing line: $message", message.contains("lost"))
        }
    }

    @Test
    fun theExpiryPath_blamesTheQueue_whenALossHappenedBeforeIt() {
        // DEADLINE 0, SO THE LOOP NEVER RUNS. `withTimeoutOrNull(0)` returns null before its body
        // starts, so execution goes straight to the expiry branch — the same branch the shipped
        // 120s deadline reaches, not a re-implementation of it.
        //
        // A LOSS IS CAUSED FIRST, with the same flood the other test uses: the queue is bounded and
        // shared, so enough records really do evict, and the writer records that as
        // `dropped_before=N`. The waiting line is never written, so absent-line and lost-line are
        // both true here — which is exactly the ambiguity the expiry path must resolve in favour of
        // the loss. Without the check, the message says "not seen".
        LifecycleLogCapture(awaitDeadlineMs = 0).use { capture ->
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
            // PROOF THE QUEUE REALLY FILLED: without this the test would pass on a capture that
            // never lost anything, since the expiry path would then correctly say "not seen".
            awaitEviction(capture)

            val message = runCatching {
                capture.awaitLine({ it.contains("a line that was never written") }, "an absent line")
            }.exceptionOrNull()?.message.orEmpty()

            assertTrue(
                "the expiry path must blame the queue, not the absent line: $message",
                message.contains("lost") && !message.contains("not seen within the wait"),
            )
        }
    }

    /**
     * Waits, bounded, for the writer to have recorded an eviction — the flood is asynchronous, so
     * asserting immediately would race the writer and pass for the wrong reason.
     */
    private fun awaitEviction(capture: LifecycleLogCapture) {
        val deadline = System.currentTimeMillis() + WEDGE_GUARD_MS
        while (System.currentTimeMillis() < deadline) {
            val written = capture.lines()
            if (written.any { Regex("dropped_before=([1-9][0-9]*)").containsMatchIn(it) } ||
                VoiceLifecycleDiagnostics.unreportedDropsForTest() > 0
            ) {
                return
            }
            Thread.sleep(50)
        }
        throw AssertionError("the queue never filled, so this test could not exercise a loss")
    }

    /** Runs the capture's own accounting over a line list, without touching the shared log. */
    private fun captureFailureFor(lines: List<String>, pending: Long = 0): String? = runCatching { LifecycleLogCapture.checkNothingWasLost(lines, pending) }.exceptionOrNull()?.message
}
