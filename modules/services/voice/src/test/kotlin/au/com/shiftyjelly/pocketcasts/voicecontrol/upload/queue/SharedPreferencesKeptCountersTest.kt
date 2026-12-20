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
    fun `one account keeps survive another account keeping in between`() {
        val c = counters("2026-12-16")
        repeat(20) { c.recordKeep(account) }
        c.recordKeep("other@b.c")
        assertEquals("the count is per account, not one shared slot", 20, c.keptToday(account))
        assertEquals(1, c.keptToday("other@b.c"))
    }

    @Test
    fun `accounts whose hashes collide keep separate counts`() {
        // an@b.c and c0@b.c share a hashCode; the quota must still be per account.
        val a = "an@b.c"
        val c0 = "c0@b.c"
        assertEquals(a.hashCode(), c0.hashCode())
        val c = counters("2026-12-16")
        repeat(20) { c.recordKeep(a) }
        c.recordKeep(c0)
        assertEquals(20, c.keptToday(a))
        assertEquals(1, c.keptToday(c0))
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
    fun `one keep per account - no per-day keys`() {
        val c = counters("2026-12-16")
        c.recordKeep(account)
        c.recordKeep("other@b.c")
        val prefs = ApplicationProvider.getApplicationContext<Application>()
            .getSharedPreferences(SharedPreferencesKeptCounters.PREFS, Context.MODE_PRIVATE)
        assertEquals(
            "two accounts, two days and two counts - never a key per day, full account in the key",
            setOf(
                "$account.${SharedPreferencesKeptCounters.DATE_KEY_SUFFIX}",
                "$account.${SharedPreferencesKeptCounters.COUNT_KEY_SUFFIX}",
                "other@b.c.${SharedPreferencesKeptCounters.DATE_KEY_SUFFIX}",
                "other@b.c.${SharedPreferencesKeptCounters.COUNT_KEY_SUFFIX}",
            ),
            prefs.all.keys,
        )
        assertEquals(1, prefs.getInt("$account.${SharedPreferencesKeptCounters.COUNT_KEY_SUFFIX}", -1))
    }
}
