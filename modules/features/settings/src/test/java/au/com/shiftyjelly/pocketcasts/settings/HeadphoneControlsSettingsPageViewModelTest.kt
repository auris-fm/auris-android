package au.com.shiftyjelly.pocketcasts.settings

import androidx.compose.ui.graphics.Color
import au.com.shiftyjelly.pocketcasts.analytics.testing.TestEventSink
import au.com.shiftyjelly.pocketcasts.compose.plusGold
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import com.automattic.eventhorizon.EventHorizon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock

class HeadphoneControlsSettingsPageViewModelTest {
    private val viewModel = HeadphoneControlsSettingsPageViewModel(
        eventHorizon = EventHorizon(TestEventSink()),
        settings = mock<Settings>(),
    )

    @Test
    fun `add bookmark is always available with no upsell`() {
        val state = viewModel.state.value

        assertTrue(state.isAddBookmarkEnabled)
        assertNull(state.addBookmarkIconId)
        assertEquals(Color.plusGold, state.addBookmarkIconColor)
    }
}
