package au.com.shiftyjelly.pocketcasts.voicecontrol.playback

import android.content.Context
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class AudioManagerVolumeSinkTest {
    private val audioManager =
        ApplicationProvider.getApplicationContext<Context>().getSystemService(Context.AUDIO_SERVICE) as AudioManager

    @Test
    fun `a non-zero delta on a 15-step device moves at least one step down`() {
        // 15-step maximum, like a Pixel: the scaled default delta is 2 * 15 / 100 = 0, so the
        // old sink said it worked and changed nothing. A non-zero delta must move one step.
        assertEquals("fixture assumes a 15-step stream", 15, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 2, 0)
        val sink = AudioManagerVolumeSink(ApplicationProvider.getApplicationContext())

        sink.adjustVolume(-2)

        assertEquals(1, audioManager.getStreamVolume(AudioManager.STREAM_MUSIC))
    }

    @Test
    fun `a non-zero delta on a 15-step device moves at least one step up`() {
        assertEquals(15, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 4, 0)
        val sink = AudioManagerVolumeSink(ApplicationProvider.getApplicationContext())

        sink.adjustVolume(2)

        assertEquals(5, audioManager.getStreamVolume(AudioManager.STREAM_MUSIC))
    }

    @Test
    fun `a large delta still scales and clamps at the limits`() {
        assertEquals(15, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 2, 0)
        val sink = AudioManagerVolumeSink(ApplicationProvider.getApplicationContext())

        sink.adjustVolume(-100)
        assertEquals("full down reaches the floor", 0, audioManager.getStreamVolume(AudioManager.STREAM_MUSIC))

        sink.adjustVolume(200)
        assertEquals("beyond-full up clamps at the ceiling", 15, audioManager.getStreamVolume(AudioManager.STREAM_MUSIC))
    }

    @Test
    fun `set volume still scales to the device range`() {
        assertEquals(15, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
        val sink = AudioManagerVolumeSink(ApplicationProvider.getApplicationContext())

        val response = sink.setVolume(50)

        assertEquals(7, audioManager.getStreamVolume(AudioManager.STREAM_MUSIC))
        assertTrue(response is au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceResponse.Earcon)
    }
}
