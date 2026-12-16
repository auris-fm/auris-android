package au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The capture must fail loudly when the bounded queue discarded a record, otherwise a test that
 * waits for that record fails as "missing" and sends whoever reads it hunting a timing bug.
 *
 * Overflow is injected through the loss counter rather than by flooding the real queue: the queue
 * and counter are process-global, so flooding would bleed into every later test in the JVM.
 */
class LifecycleCaptureLossTest {
    @Test
    fun aDiscardedRecord_isReportedAsLoss_notAsAnAbsentLine() {
        VoiceLifecycleDiagnostics.recordLossForTest(3)
        val reported = runCatching { LifecycleLogCapture().use { it.lines() } }
            .exceptionOrNull()
            ?.message
            .orEmpty()
        assertTrue(
            "the capture must blame the queue, not the event: $reported",
            reported.contains("lost") && reported.contains("evicted"),
        )
        // The count is process-global and the capture read without claiming it, so clear it:
        // every later test in this JVM would otherwise fail on this test's injected loss.
        VoiceLifecycleDiagnostics.record(
            VoiceLifecycleDiagnostics.Event(
                kind = VoiceLifecycleDiagnostics.Kind.Turn,
                reason = VoiceLifecycleDiagnostics.Reason.TurnFeedbackDropped,
                source = VoiceLifecycleDiagnostics.Source.Cloud,
                feedbackKind = "clear-injected-loss",
            ),
        )
        kotlinx.coroutines.runBlocking { VoiceLifecycleDiagnostics.awaitClaimedForTest() }
    }
}
