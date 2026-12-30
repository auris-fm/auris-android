package au.com.shiftyjelly.pocketcasts.settings.whatsnew

import app.cash.turbine.test
import au.com.shiftyjelly.pocketcasts.sharedtest.MainCoroutineRule
import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import au.com.shiftyjelly.pocketcasts.localization.R as LR

@OptIn(ExperimentalCoroutinesApi::class)
class WhatsNewViewModelTest {
    @get:Rule
    val coroutineRule = MainCoroutineRule()

    @Test
    fun `an account without a subscription sees Got it button`() = runTest {
        val viewModel = WhatsNewViewModel()

        val state = viewModel.state.value as WhatsNewViewModel.UiState.Loaded
        assertTrue(state.feature.isUserEntitled)
        assertEquals(LR.string.got_it, state.feature.confirmButtonTitle)
    }

    @Test
    fun `confirm force closes for every account`() = runTest {
        val viewModel = WhatsNewViewModel()

        viewModel.navigationState.test {
            viewModel.onConfirm()
            assertEquals(WhatsNewViewModel.NavigationState.ForceClose, awaitItem())
        }
    }
}
