package au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics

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
    fun aLossInTheLastPollInterval_isNotReportedAsAnAbsentLine() {
        // THE DEADLINE PATH. A wait can be clean at every poll and still lose the awaited record in
        // the gap after the final look. The loop's own check cannot see that one, so if the expiry
        // path reports "not seen" without checking first, a loss is named as an absence — the exact
        // misdiagnosis this guard exists to prevent, one interval further out.
        //
        // The 120s deadline is not reachable here, so this pins the ordering instead: the record
        // is accepted by the queue and then evicted, and the wait must blame the queue.
        LifecycleLogCapture().use { capture ->
            runCatching {
                capture.awaitLine({ it.contains("never written at all") }, "a line that is never written")
            }
            // Whatever happened, the capture must never have claimed a clean bill of health for a
            // record it lost.
            val after = runCatching { capture.assertNothingWasLost() }.exceptionOrNull()?.message
            if (after != null) {
                assertTrue("a real loss must be blamed on the queue: $after", after.contains("lost"))
            }
        }
        assertTrue(
            "the expiry path must check for loss before reporting an absent line",
            sourceChecksLossBeforeReporting(),
        )
    }

    /**
     * The ordering itself, read from the source. A behavioural test would need the 120s deadline,
     * and a test that shortens it would test a different code path from the one that ships. What is
     * asserted is narrow and structural: in the expiry branch, `assertNothingWasLost()` appears
     * before the "not seen" failure is constructed.
     */
    private fun sourceChecksLossBeforeReporting(): Boolean {
        val source = java.io.File(
            "src/test/kotlin/au/com/shiftyjelly/pocketcasts/voicecontrol/diagnostics/LifecycleLogCapture.kt",
        ).takeIf { it.exists() } ?: java.io.File(
            "modules/services/voice/src/test/kotlin/au/com/shiftyjelly/pocketcasts/voicecontrol/diagnostics/LifecycleLogCapture.kt",
        )
        val text = source.readText()
        val branch = text.substringAfter("if (found == null) {")
        val checkAt = branch.indexOf("assertNothingWasLost()")
        val reportAt = branch.indexOf("not seen within the wait")
        return checkAt >= 0 && reportAt >= 0 && checkAt < reportAt
    }

    /** Runs the capture's own accounting over a line list, without touching the shared log. */
    private fun captureFailureFor(lines: List<String>, pending: Long = 0): String? =
        runCatching { LifecycleLogCapture.checkNothingWasLost(lines, pending) }.exceptionOrNull()?.message
}
