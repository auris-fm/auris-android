package au.com.shiftyjelly.pocketcasts.repositories.endofyear

import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.UserSetting
import java.time.Instant
import java.time.Year
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * Year-in-review sync is a hard off in code: it never sends playback history
 * or ratings to Pocket Casts, whatever the flags or sign-in state say.
 */
class EndOfYearSyncImplTest {
    private val lastSyncYear = mock<UserSetting<Int>> { on { value } doReturn 0 }
    private val lastSyncTimestamp = mock<UserSetting<Instant>> { on { value } doReturn Instant.EPOCH }
    private val settings = mock<Settings> {
        on { lastEoySyncYear } doReturn lastSyncYear
        on { lastEoySyncTimestamp } doReturn lastSyncTimestamp
    }

    private val sync = EndOfYearSyncImpl(
        settings = settings,
    )

    @Test
    fun `sync is a hard off`() = runTest {
        assertFalse(sync.sync(Year.of(2026)))
    }

    @Test
    fun `sync never touches the sync markers`() = runTest {
        sync.sync(Year.of(2026))
        verify(lastSyncYear, never()).set(any(), any(), any(), any())
        verify(lastSyncTimestamp, never()).set(any(), any(), any(), any())
    }
}
