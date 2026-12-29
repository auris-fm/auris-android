package au.com.shiftyjelly.pocketcasts.endofyear.playback2026

import android.content.Context
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions

/**
 * Playback builds on Pocket Casts' servers: its entry point is a hard off in
 * code, whatever the flags say.
 */
class Playback2026Test {
    @Test
    fun `start never opens the playback screen`() {
        val context = mock<Context>()

        Playback2026.start(context, Playback2026.Source.Profile)

        verifyNoInteractions(context)
    }
}
