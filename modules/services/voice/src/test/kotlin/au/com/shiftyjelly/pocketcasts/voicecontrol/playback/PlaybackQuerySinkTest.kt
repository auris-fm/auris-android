package au.com.shiftyjelly.pocketcasts.voicecontrol.playback

import au.com.shiftyjelly.pocketcasts.models.entity.PodcastEpisode
import au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackManager
import java.util.Calendar
import java.util.Date
import java.util.GregorianCalendar
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * A local sink's tag must describe its text (spec f02bc647 review, reviewer a253186e): the
 * publish-date line is an English template, so it must be FORMATTED in English too. Formatting
 * with the device locale on a zh phone produced Chinese month names under an "en" tag — the
 * exact text/voice separation this PR exists to remove.
 */
class PlaybackQuerySinkTest {

    private fun sinkWithEpisode(publishedAt: Date): PlaybackQuerySink {
        val manager = mock<PlaybackManager>()
        whenever(manager.getCurrentEpisode()).thenReturn(
            PodcastEpisode(
                uuid = "episode-id",
                publishedDate = publishedAt,
                podcastUuid = "podcast-id",
            ),
        )
        return PlaybackQuerySink(manager)
    }

    @Test
    fun `the publish date is formatted in English even on a Chinese device`() {
        val originalLocale = Locale.getDefault()
        Locale.setDefault(Locale.CHINA)
        try {
            val publishedAt = GregorianCalendar(2026, Calendar.DECEMBER, 26).time
            val spoken = sinkWithEpisode(publishedAt).publishDate()
            assertEquals("December 26, 2026", spoken.text)
            assertEquals("en", spoken.language)
        } finally {
            Locale.setDefault(originalLocale)
        }
    }
}
