package au.com.shiftyjelly.pocketcasts.endofyear.playback2026

import android.content.Context
import com.automattic.eventhorizon.EndOfYearStoryOpenSourceType
import java.time.Year

object Playback2026 {
    val YEAR: Year = Year.of(2026)

    /** Where the stories were opened from: `end_of_year_stories_shown`'s `source`. */
    enum class Source(val analyticsValue: EndOfYearStoryOpenSourceType) {
        Modal(EndOfYearStoryOpenSourceType.Modal),
        Profile(EndOfYearStoryOpenSourceType.Profile),
        UserLogin(EndOfYearStoryOpenSourceType.UserLogin),
        DeepLink(EndOfYearStoryOpenSourceType.DeepLink),
        WhatsNew(EndOfYearStoryOpenSourceType.WhatsNew),
    }

    // Playback builds on Pocket Casts' servers: hard off in code, whatever the
    // flags say.
    @Suppress("UNUSED_PARAMETER")
    fun start(context: Context, source: Source) = Unit
}
