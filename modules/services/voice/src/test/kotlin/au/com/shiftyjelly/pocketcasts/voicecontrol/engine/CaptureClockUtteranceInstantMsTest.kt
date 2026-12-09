package au.com.shiftyjelly.pocketcasts.voicecontrol.engine

import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CaptureHardware
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The production capture-instant conversion: the ACTIVE snapshot's accounted absolute frame for
 * sample zero, matched to the caller's generation, converted against the capture clock. A fake
 * instant provider cannot cover this class -- it IS the code under test here.
 */
class CaptureClockUtteranceInstantMsTest {
    private class FakeHardware(
        private val origin: LongArray?,
        private val clock: LongArray?,
        private val continuous: Boolean = true,
    ) : CaptureHardware {
        override fun startCaptureAndVad(sampleRate: Int, channels: Int, assetManager: android.content.res.AssetManager) = true
        override fun stopCaptureAndVad() {}
        override fun openInputCapture(sampleRate: Int, channels: Int) = 0
        override fun startInputStream() = true
        override fun closeInputCapture() {}
        override fun isCapturing() = false
        override fun waitForVadEvent(timeoutMs: Int, generationOut: LongArray, raisedAtMsOut: LongArray) = 0
        override fun getSpeechPcm(buffer: ShortArray) = 0
        override fun getSpeechPcmRange(out: ShortArray, fromSample: Int) = 0
        override fun getSpeechPcmSize() = 0
        override fun getSpeechOnsetSample() = 0
        override fun getInProgressSnapshot(buffer: ShortArray, header: LongArray) = 0
        override fun setEarlyWakeCutoff(samples: Int) {}
        override fun getSpeechEndSample() = 0
        override fun getSpeechEndStreamPosition() = 0L
        override fun getFramesConsumed() = 0L
        override fun getCaptureClock(): LongArray? = clock
        // The interface contract: the origin only describes the utterance the caller's
        // generation names, and only while the capture accounting is STILL continuous -- a drop
        // or overrun after the onset invalidates positions the same as one before it. (The real
        // hardware enforces both in native; the fake mirrors them.)
        override fun getInProgressOrigin(utteranceGeneration: Long): LongArray? =
            origin?.takeIf { it[0] == utteranceGeneration && continuous }
    }

    @Test
    fun `converts the accounted origin plus the sample offset against the clock`() {
        // origin frame 48000 at clock time 5_000 ms, 16 kHz: sample 1600 later -> 5100 ms.
        val clock = longArrayOf(48000, 5_000_000_000L, 16000, 1)
        val instant = CaptureClockUtteranceInstantMs(FakeHardware(longArrayOf(7, 48000), clock))
        assertEquals(5100L, instant.instantMs(7, 1600L))
    }

    @Test
    fun `a stale generation is absent, never the completed segment or stream start`() {
        val clock = longArrayOf(48000, 5_000_000_000L, 16000, 1)
        // Origin carries generation 8; the caller's snapshot is generation 7 -- completed metadata.
        val instant = CaptureClockUtteranceInstantMs(FakeHardware(longArrayOf(8, 48000), clock))
        assertNull(instant.instantMs(7, 1600L))
    }

    @Test
    fun `continuity lost after the onset stays absent`() {
        val clock = longArrayOf(48000, 5_000_000_000L, 16000, 1)
        // The origin was valid at onset; a ring drop or HAL overrun since then invalidates it.
        val instant = CaptureClockUtteranceInstantMs(
            FakeHardware(longArrayOf(7, 48000), clock, continuous = false),
        )
        assertNull(instant.instantMs(7, 1600L))
    }

    @Test
    fun `absent origin or absent clock stays absent`() {
        val clock = longArrayOf(48000, 5_000_000_000L, 16000, 1)
        assertNull(CaptureClockUtteranceInstantMs(FakeHardware(null, clock)).instantMs(7, 0L))
        assertNull(CaptureClockUtteranceInstantMs(FakeHardware(longArrayOf(7, 48000), null)).instantMs(7, 0L))
        // A non-observable clock observation is absence too.
        val dark = longArrayOf(48000, 5_000_000_000L, 16000, 0)
        assertNull(CaptureClockUtteranceInstantMs(FakeHardware(longArrayOf(7, 48000), dark)).instantMs(7, 0L))
    }
}
