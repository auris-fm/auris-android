package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import androidx.test.platform.app.InstrumentationRegistry
import au.com.shiftyjelly.pocketcasts.account.viewmodel.SignInError
import au.com.shiftyjelly.pocketcasts.account.viewmodel.SignInState
import au.com.shiftyjelly.pocketcasts.account.viewmodel.SignInViewModel
import au.com.shiftyjelly.pocketcasts.compose.AppTheme
import au.com.shiftyjelly.pocketcasts.repositories.podcast.PodcastManager
import au.com.shiftyjelly.pocketcasts.repositories.subscription.SubscriptionManager
import au.com.shiftyjelly.pocketcasts.repositories.sync.SyncManager
import au.com.shiftyjelly.pocketcasts.ui.theme.Theme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner

/**
 * The email sign-in hosted inside setup. The form state is remembered across recompositions, so
 * a server error shown on the page survives the user editing the email afterwards.
 */
@RunWith(RobolectricTestRunner::class)
class SetupEmailSignInTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var viewModel: SignInViewModel

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        viewModel = SignInViewModel(
            syncManager = mock(),
            subscriptionManager = mock(),
            podcastManager = mock(),
        )
    }

    @After
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private val fallbackError: String
        get() = InstrumentationRegistry.getInstrumentation()
            .targetContext.getString(au.com.shiftyjelly.pocketcasts.localization.R.string.onboarding_setup_sign_in_connection_error)

    @Test
    fun `a server error survives editing the email afterwards`() {
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                SetupEmailSignIn(
                    onSignedIn = {},
                    viewModel = viewModel,
                )
            }
        }

        // A failed request shows the connection error on the page (the composable's fallback
        // text, since the state carries no message).
        viewModel.signInState.value = SignInState.Failure(mutableSetOf(SignInError.SERVER), message = null)
        composeTestRule.onNodeWithText(fallbackError).assertExists()

        // Editing the email recomposes the page; the remembered form keeps the error.
        composeTestRule.onNode(hasSetTextAction()).performTextInput("listener@example.com")

        composeTestRule.onNodeWithText(fallbackError).assertExists()
    }
}
