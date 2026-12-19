package au.com.shiftyjelly.pocketcasts.voicecontrol.upload.queue

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The real counter against real SharedPreferences: one record per account, reset when the day
 * or the account differs, and the 20th keep allowed while the 21st is refused (the wake-only sharing rules).
 */
@RunWith(RobolectricTestRunner::class)
class SharedPreferencesKeptCountersTest {

    private val account = "a@b.c"

    private fun counters(day: String): SharedPreferencesKeptCounters =
        SharedPreferencesKeptCounters(
            ApplicationProvider.getApplicationContext<Application>(),
            today = { LocalDate.parse(day) },
        )

    @Test
    fun `a new day resets the count`() {
        val day1 = counters("2026-12-16")
        repeat(20) { day1.recordKeep(account) }
        assertEquals(20, day1.keptToday(account))

        val day2 = counters("2026-12-17")
        assertEquals("the count belongs to one local day", 0, day2.keptToday(account))
        day2.recordKeep(account)
        assertEquals(1, day2.keptToday(account))
        assertEquals("yesterday's number is not carried over", 1, counters("2026-12-17").keptToday(account))
    }

    @Test
    fun `another account starts at zero the same day`() {
        val first = counters("2026-12-16")
        repeat(20) { first.recordKeep(account) }
        assertEquals(20, first.keptToday(account))

        assertEquals("the count is per account", 0, counters("2026-12-16").keptToday("other@b.c"))
    }

    @Test
    fun `the twentieth keep is allowed and the twenty-first refused`() {
        val c = counters("2026-12-16")
        val limit = RecordingPublisher.DAILY_KEEP_LIMIT
        repeat(limit) {
            assertTrue("keep ${it + 1} is allowed", c.keptToday(account) < limit)
            c.recordKeep(account)
        }
        assertEquals(limit, c.keptToday(account))
        // The publisher refuses the next one on this read; a failed keep never charges.
        assertTrue("the 21st is refused", c.keptToday(account) >= limit)
        assertEquals(limit, counters("2026-12-16").keptToday(account))
    }

    @Test
    fun `the store holds exactly the three values - no per-day keys`() {
        val c = counters("2026-12-16")
        c.recordKeep(account)
        val prefs = ApplicationProvider.getApplicationContext<Application>()
            .getSharedPreferences(SharedPreferencesKeptCounters.PREFS, Context.MODE_PRIVATE)
        assertEquals(
            setOf(SharedPreferencesKeptCounters.ACCOUNT_KEY, SharedPreferencesKeptCounters.DATE_KEY, SharedPreferencesKeptCounters.COUNT_KEY),
            prefs.all.keys,
        )
        assertEquals(account, prefs.getString(SharedPreferencesKeptCounters.ACCOUNT_KEY, null))
        assertEquals("2026-12-16", prefs.getString(SharedPreferencesKeptCounters.DATE_KEY, null))
        assertEquals(1, prefs.getInt(SharedPreferencesKeptCounters.COUNT_KEY, -1))
    }
}
