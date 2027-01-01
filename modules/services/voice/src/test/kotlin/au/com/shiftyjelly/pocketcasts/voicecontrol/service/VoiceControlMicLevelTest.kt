package au.com.shiftyjelly.pocketcasts.voicecontrol.service

import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The mic-level mapping step 3's wave breathes with: the frame RMS normalises against full scale,
 * then eases with fast attack and slow decay; no capture means 0.
 */
class VoiceControlMicLevelTest {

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
    fun `the rms helper matches the gate's formula`() {
        val samples = ShortArray(320) { 1000 }
        assertEquals(1000.0, VoiceControlMicLevel.rms(samples), 0.001)
        // A mix of +a/-a has RMS a.
        val alternating = ShortArray(320) { if (it % 2 == 0) 2000 else -2000 }
        assertEquals(2000.0, VoiceControlMicLevel.rms(alternating), 0.001)
        assertEquals(0.0, VoiceControlMicLevel.rms(ShortArray(0)), 0.001)
        assertEquals(sqrt(1000.0 * 1000.0 / 2), VoiceControlMicLevel.rms(shortArrayOf(1000, 0)), 0.001)
    }
}
