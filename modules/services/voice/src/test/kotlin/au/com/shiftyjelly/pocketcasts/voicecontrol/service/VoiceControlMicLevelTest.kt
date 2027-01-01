package au.com.shiftyjelly.pocketcasts.voicecontrol.service

import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupCaptureStatus
import au.com.shiftyjelly.pocketcasts.voicecontrol.mic.MicLevelReader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The mic-level mapping step 3's wave breathes with: the frame RMS normalises against full scale,
 * then eases with fast attack and slow decay; no capture means 0. The poller itself is cold: it
 * reads only while collected and capturing, and stops when capture stops or the collector leaves.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceControlMicLevelTest {

    private class FakeCaptureStatus : SetupCaptureStatus {
        override val capturing = MutableStateFlow(false)
    }

    private class CountingReader : MicLevelReader {
        var reads = 0
        override fun read(): Double {
            reads++
            return 2000.0
        }
    }

    @Test
    fun `no capture is zero whatever the frame says`() {
        assertEquals(0f, VoiceControlMicLevel.nextLevel(previous = 0.8f, rms = 3000.0, capturing = false))
    }

    @Test
    fun `the rms normalises against full scale and clips`() {
        assertEquals(0f, VoiceControlMicLevel.nextLevel(previous = 0f, rms = 0.0, capturing = true))
        // One tick eases half the way to the normalised raw level; loud input clips at full scale.
        assertEquals(0.125f, VoiceControlMicLevel.nextLevel(previous = 0f, rms = 1000.0, capturing = true))
        assertEquals(0.5f, VoiceControlMicLevel.nextLevel(previous = 0f, rms = 8000.0, capturing = true))
        assertEquals(0.75f, VoiceControlMicLevel.nextLevel(previous = 0.5f, rms = 8000.0, capturing = true))
    }

    @Test
    fun `a rising level attacks fast`() {
        val next = VoiceControlMicLevel.nextLevel(previous = 0f, rms = VoiceControlMicLevel.FULL_SCALE_RMS, capturing = true)
        assertEquals(0.5f, next)
    }

    @Test
    fun `a falling level decays slowly`() {
        val next = VoiceControlMicLevel.nextLevel(previous = 1f, rms = 0.0, capturing = true)
        assertEquals(0.9f, next)
    }

    @Test
    fun `a tick sequence rises quickly and falls over a few hundred ms`() {
        var level = 0f
        // ~0.4s of loud speech at 50 ms ticks.
        repeat(8) { level = VoiceControlMicLevel.nextLevel(level, VoiceControlMicLevel.FULL_SCALE_RMS, true) }
        assertEquals(0.9961f, level, 0.01f)
        // ~0.3s of silence.
        repeat(6) { level = VoiceControlMicLevel.nextLevel(level, 0.0, true) }
        assertEquals(0.53f, level, 0.02f)
    }

    @Test
    fun `the poller reads while collected and capturing, and stops when capture stops`() = runTest {
        val captureStatus = FakeCaptureStatus()
        val reader = CountingReader()
        val micLevel = VoiceControlMicLevel(captureStatus, reader, CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler)))

        captureStatus.capturing.value = true
        val job = launch { micLevel.level.collect {} }
        // 5 poll periods: about 5 reads while the collector is live and capture is running.
        testScheduler.advanceTimeBy(VoiceControlMicLevel.POLL_MS * 5)
        val readsWhileCapturing = reader.reads
        assertTrue("reads while collected and capturing", readsWhileCapturing >= 3)

        captureStatus.capturing.value = false
        // 5 more periods with capture off: the poll must not add any reads.
        testScheduler.advanceTimeBy(VoiceControlMicLevel.POLL_MS * 5)
        assertEquals("still reading after capture stopped", readsWhileCapturing, reader.reads)
        assertEquals("level fell back to 0", 0f, micLevel.level.value)

        captureStatus.capturing.value = true
        testScheduler.advanceTimeBy(VoiceControlMicLevel.POLL_MS * 5)
        assertTrue("resumed reading when capture resumed", reader.reads > readsWhileCapturing)

        // The last collector leaves: within the stop timeout at most the in-flight poll and one
        // tick can read, and after the timeout no more reads at all.
        job.cancel()
        val readsBeforeLeave = reader.reads
        testScheduler.advanceTimeBy(VoiceControlMicLevel.POLL_MS * 2)
        testScheduler.runCurrent()
        val readsAtTimeout = reader.reads
        assertTrue("more than the in-flight poll and one tick after the last collector left", readsAtTimeout <= readsBeforeLeave + 2)
        testScheduler.advanceTimeBy(VoiceControlMicLevel.POLL_MS * 5)
        testScheduler.runCurrent()
        assertEquals("kept reading after the stop timeout", readsAtTimeout, reader.reads)
    }

    @Test
    fun `no reads without a collector`() = runTest {
        val captureStatus = FakeCaptureStatus()
        val reader = CountingReader()
        val micLevel = VoiceControlMicLevel(captureStatus, reader, CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler)))

        captureStatus.capturing.value = true
        testScheduler.advanceTimeBy(VoiceControlMicLevel.POLL_MS * 5)
        assertEquals("polling with nobody collecting", 0, reader.reads)
        assertEquals(0f, micLevel.level.value)
    }
}
