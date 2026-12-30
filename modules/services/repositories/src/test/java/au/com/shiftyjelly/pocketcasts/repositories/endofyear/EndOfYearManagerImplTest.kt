package au.com.shiftyjelly.pocketcasts.repositories.endofyear

import au.com.shiftyjelly.pocketcasts.models.db.dao.EndOfYearDao
import java.time.Clock
import java.time.Instant
import java.time.Year
import java.time.ZoneOffset
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever

/**
 * Year in review builds on Pocket Casts' servers: eligibility is a hard off
 * in code, whatever the flags say.
 */
class EndOfYearManagerImplTest {
    private val endOfYearDao = mock<EndOfYearDao>()
    private val clock = Clock.fixed(Instant.parse("2026-06-01T00:00:00Z"), ZoneOffset.UTC)
    private val manager = EndOfYearManagerImpl(endOfYearDao, clock)

    @Test
    fun `an account with plenty of playback is never eligible`() = runTest {
        whenever(endOfYearDao.getTotalPlaybackTime(any(), any())).thenReturn(24 * 60 * 60.0)

        assertFalse(manager.isEligibleForEndOfYear(Year.of(2026)))
    }

    @Test
    fun `eligibility reads no playback at all`() = runTest {
        manager.isEligibleForEndOfYear(Year.of(2026))

        verifyNoInteractions(endOfYearDao)
    }
}
