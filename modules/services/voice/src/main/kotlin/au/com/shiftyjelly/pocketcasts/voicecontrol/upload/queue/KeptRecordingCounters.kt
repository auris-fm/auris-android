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
 * The one counter the queue keeps (core PR 331): at most [RecordingPublisher.DAILY_KEEP_LIMIT]
 * recordings kept per account per device-local day. Exactly three stored values — the account,
 * the day, the count — and the count reads as zero whenever either the day or the account
 * differs, so no other account inherits a count and no per-day keys pile up.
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

@Singleton
class SharedPreferencesKeptCounters(
    @ApplicationContext context: Context,
    /** Today's date; the system clock in production, frozen in tests. */
    private val today: () -> LocalDate = { LocalDate.now() },
) : KeptRecordingCounters {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun keptToday(account: String): Int {
        if (prefs.getString(ACCOUNT_KEY, null) != account) return 0
        if (prefs.getString(DATE_KEY, null) != today().toString()) return 0
        return prefs.getInt(COUNT_KEY, 0)
    }

    override fun recordKeep(account: String) {
        prefs.edit()
            .putString(ACCOUNT_KEY, account)
            .putString(DATE_KEY, today().toString())
            .putInt(COUNT_KEY, keptToday(account) + 1)
            .apply()
    }

    companion object {
        const val PREFS = "voice_sharing_choice"
        const val ACCOUNT_KEY = "kept_account"
        const val DATE_KEY = "kept_date"
        const val COUNT_KEY = "kept_count"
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
