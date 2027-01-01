package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import org.junit.Assert.assertEquals
import org.junit.Test

/** The wave's swing share: a quiet floor keeps it visible when silent; level 1 fills it. */
class SetupWaveAmplitudeTest {

    @Test
    fun `silent audio keeps the quiet floor`() {
        assertEquals(0.2f, setupWaveAmplitudeFraction(0f))
    }

    @Test
    fun `full scale fills the swing`() {
        assertEquals(1f, setupWaveAmplitudeFraction(1f))
    }

    @Test
    fun `mid levels interpolate linearly`() {
        assertEquals(0.6f, setupWaveAmplitudeFraction(0.5f))
    }

    @Test
    fun `out-of-range levels clamp`() {
        assertEquals(0.2f, setupWaveAmplitudeFraction(-1f))
        assertEquals(1f, setupWaveAmplitudeFraction(2f))
    }
}
