package au.com.shiftyjelly.pocketcasts.voicecontrol.upload.queue

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The one counter the queue keeps: the local date and how many recordings were kept that day
 * (core PR 331 — at most 20 per device-local day for the signed-in account).
 *
 * It lives in the same settings store as the sharing choice, so it needs no separate state and
 * dies with the app's data like every other collection fact.
 */
interface KeptRecordingCounters {

    /** Recordings kept so far today, device-local day. */
    fun keptToday(): Int

    /** Charges one kept recording to today's count. */
    fun recordKeep()
}

@Module
@InstallIn(SingletonComponent::class)
object KeptCountersModule {

    @Provides
    @Singleton
    fun provideKeptRecordingCounters(impl: SharedPreferencesKeptCounters): KeptRecordingCounters = impl
}

@Singleton
class SharedPreferencesKeptCounters @Inject constructor(
    @ApplicationContext context: Context,
) : KeptRecordingCounters {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun keptToday(): Int {
        val today = LocalDate.now().toString()
        return prefs.getInt(countKey(today), 0)
    }

    override fun recordKeep() {
        val today = LocalDate.now().toString()
        prefs.edit()
            .putInt(countKey(today), prefs.getInt(countKey(today), 0) + 1)
            .putString(LAST_DATE_KEY, today)
            .apply()
    }

    /** Yesterday's count can never limit today: only today's count is ever read. */
    private fun countKey(day: String) = "$COUNT_PREFIX$day"

    companion object {
        const val PREFS = "voice_sharing_choice"
        private const val COUNT_PREFIX = "kept_count_"
        private const val LAST_DATE_KEY = "kept_last_date"
    }
}
