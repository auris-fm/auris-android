package au.com.shiftyjelly.pocketcasts.endofyear.playback2026

import au.com.shiftyjelly.pocketcasts.repositories.endofyear.EndOfYearManager
import au.com.shiftyjelly.pocketcasts.repositories.endofyear.PlaybackStats
import au.com.shiftyjelly.pocketcasts.sharedtest.MainCoroutineRule
import java.time.Year
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class Playback2026ViewModelTest {
    @get:Rule
    val coroutineRule = MainCoroutineRule()

    private val stats = PlaybackStats(
        podcasts = emptyList(),
        monthlySeconds = List(12) { 60.0 },
        lastYearSeconds = 0.0,
        startedEpisodeCount = 0,
        completedEpisodeCount = 0,
    )

    private val endOfYearManager = mock<EndOfYearManager>()

    @Test
    fun `reads local stats and never calls the server`() = runTest {
        whenever(endOfYearManager.getPlaybackStats(Year.of(2026))).thenReturn(stats)

        val viewModel = Playback2026ViewModel(endOfYearManager)

        assertEquals(stats.toPlaybackPayload(Year.of(2026), archetype = null), viewModel.payload.value)
    }
}
