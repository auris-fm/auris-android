package au.com.shiftyjelly.pocketcasts.voicecontrol.speaker

import au.com.shiftyjelly.pocketcasts.voicecontrol.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The same-speaker check stays behind a debug-only build boundary: the unit tests run
 * the debug variant, so the flag is true here, and its release value is the same
 * `BuildConfig.DEBUG` read the rest of the build boundary uses (never a runtime switch).
 */
class SpeakerCheckFlagTest {
    @Test
    fun `the flag is the debug build boundary`() {
        assertEquals(BuildConfig.DEBUG, SpeakerCheckFlag.enabled)
    }
}
