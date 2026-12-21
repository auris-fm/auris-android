package au.com.shiftyjelly.pocketcasts.voicecontrol.upload.queue

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.time.LocalDate
import javax.inject.Singleton

/**
 * The one counter the queue keeps (the wake-only sharing rules): at most [RecordingPublisher.DAILY_KEEP_LIMIT]
 * recordings kept per account per device-local day. Each account carries its own day and count,
 * so one account's keeps are never lost because another kept a recording after it — and a count
 * reads as zero whenever its own day differs, so no per-day keys pile up.
 *
 * It lives in the same settings store as the sharing choice, so it dies with the app's data
 * like every other collection fact.
 */
interface KeptRecordingCounters {

    /** Recordings the [account] has kept so far today, device-local day. */
    fun keptToday(account: String): Int

    /** Charges one kept recording to [account]'s count for today. */
    fun recordKeep(account: String)
}

class SharedPreferencesKeptCounters(
    @ApplicationContext context: Context,
    /** Today's date; the system clock in production, frozen in tests. */
    private val today: () -> LocalDate = { LocalDate.now() },
) : KeptRecordingCounters {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun keptToday(account: String): Int {
        if (prefs.getString(dateKey(account), null) != today().toString()) return 0
        return prefs.getInt(countKey(account), 0)
    }

    override fun recordKeep(account: String) {
        prefs.edit()
            .putString(dateKey(account), today().toString())
            .putInt(countKey(account), keptToday(account) + 1)
            .apply()
    }

    // Full account in the key (the same scheme the choice store uses): a hash collides
    // (an@b.c and c0@b.c do), and collided accounts would share one quota.
    private fun dateKey(account: String) = "$account.$DATE_KEY_SUFFIX"
    private fun countKey(account: String) = "$account.$COUNT_KEY_SUFFIX"

    companion object {
        const val PREFS = "voice_sharing_choice"
        const val DATE_KEY_SUFFIX = "kept_date"
        const val COUNT_KEY_SUFFIX = "kept_count"
    }
}

@Module
@InstallIn(SingletonComponent::class)
object KeptCountersModule {

    @Provides
    @Singleton
    fun provideKeptRecordingCounters(
        @ApplicationContext context: Context,
    ): KeptRecordingCounters = SharedPreferencesKeptCounters(context)
}
