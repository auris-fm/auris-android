package au.com.shiftyjelly.pocketcasts.repositories.endofyear

import au.com.shiftyjelly.pocketcasts.preferences.Settings
import java.time.Instant
import java.time.Year
import javax.inject.Inject
import javax.inject.Singleton

interface EndOfYearSync {
    suspend fun sync(year: Year = EndOfYearManager.YEAR_TO_SYNC): Boolean
    suspend fun reset()
}

@Singleton
class EndOfYearSyncImpl @Inject constructor(
    settings: Settings,
) : EndOfYearSync {
    private val timestampSetting = settings.lastEoySyncTimestamp
    private val yearSetting = settings.lastEoySyncYear

    override suspend fun sync(year: Year): Boolean {
        // Year-in-review sync sends playback history and ratings to Pocket
        // Casts: hard off in code, whatever the flags say.
        return false
    }

    override suspend fun reset() {
        yearSetting.set(0, updateModifiedAt = false)
        timestampSetting.set(Instant.EPOCH, updateModifiedAt = false)
    }
}
