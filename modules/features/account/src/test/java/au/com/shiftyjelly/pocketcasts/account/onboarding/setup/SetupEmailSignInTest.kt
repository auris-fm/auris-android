package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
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
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import au.com.shiftyjelly.pocketcasts.localization.R as LR

/**
 * The email sign-in hosted inside setup. The form state is remembered across recompositions, so
 * a server error shown on the page survives the user editing the email afterwards; back leaves
 * the page from the email step and returns to the email field from the code step.
 */
@RunWith(RobolectricTestRunner::class)
class SetupEmailSignInTest {
    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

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
            .targetContext.getString(LR.string.onboarding_setup_sign_in_connection_error)

    private fun setContent(onBack: () -> Unit = {}, isSetup: Boolean = true) {
        composeTestRule.setContent {
            AppTheme(Theme.ThemeType.LIGHT) {
                SetupEmailSignIn(
                    onSignedIn = {},
                    onBack = onBack,
                    isSetup = isSetup,
                    viewModel = viewModel,
                )
            }
        }
    }

    /** The system back press, as the activity's back dispatcher delivers it. */
    private fun pressBack() {
        composeTestRule.runOnUiThread { composeTestRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeTestRule.waitForIdle()
    }

    @Test
    fun `the page keeps the setup chrome's mark and prompt`() {
        setContent()

        composeTestRule.onNodeWithText(
            composeTestRule.activity.getString(LR.string.sign_in_email_code_title),
        ).assertExists()
        // The chrome's brand row: the mark with "Auris" beside it.
        composeTestRule.onNodeWithText("Auris").assertExists()
    }

    @Test
    fun `an empty email leaves the continue action disabled`() {
        setContent()

        // The button (and the keyboard's Done, which follows the same rule) must not start a
        // request while the email field is empty: it would hang the spinner until the user typed.
        val button = composeTestRule.onNodeWithText(
            composeTestRule.activity.getString(LR.string.onboarding_login_continue_with_email),
        )
        button.assertExists()
        button.assertIsNotEnabled()

        // Typing an address enables it.
        composeTestRule.onNode(hasSetTextAction()).performTextInput("listener@example.com")
        button.assertIsEnabled()
    }

    @Test
    fun `a server error survives editing the email afterwards`() {
        setContent()

        // A failed request shows the connection error on the page (the composable's fallback
        // text, since the state carries no message).
        viewModel.signInState.value = SignInState.Failure(mutableSetOf(SignInError.SERVER), message = null)
        composeTestRule.onNodeWithText(fallbackError).assertExists()

        // Editing the email recomposes the page; the remembered form keeps the error.
        composeTestRule.onNode(hasSetTextAction()).performTextInput("listener@example.com")

        composeTestRule.onNodeWithText(fallbackError).assertExists()
    }

    @Test
    fun `back on the email step leaves the page for step 4`() {
        var backCalls = 0
        setContent(onBack = { backCalls++ })

        pressBack()

        assertEquals(1, backCalls)
    }

    @Test
    fun `back on the code step returns to the email field before leaving the page`() {
        var backCalls = 0
        setContent(onBack = { backCalls++ })
        composeTestRule.runOnUiThread { viewModel.step.value = SignInViewModel.Step.Code }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("6-digit code").assertExists()

        // The first back leaves the code step for the email field — it does not leave the page.
        pressBack()

        assertEquals(0, backCalls)
        assertEquals(SignInViewModel.Step.Email, viewModel.step.value)
        composeTestRule.onNodeWithText("6-digit code").assertDoesNotExist()
        composeTestRule.onNodeWithText("Continue with email").assertExists()

        // The second back, now on the email step, leaves the page.
        pressBack()

        assertEquals(1, backCalls)
    }

    @Test
    fun `outside setup, no chrome and no setup header is shown`() {
        // The signed-out entries (LoggedOut et al.) reach this page through ROUTE_SIGN_UP with
        // isSetup = false: no step meter, no brand row, no setup lead — the page's own headline only.
        setContent(isSetup = false)

        // The form is there: the page is the plain sign-in form, nothing above it.
        composeTestRule.onNode(
            androidx.compose.ui.test.hasSetTextAction(),
        ).assertExists()
        composeTestRule.onNodeWithText("Auris").assertDoesNotExist()
        composeTestRule.onNodeWithText(
            composeTestRule.activity.getString(LR.string.sign_in_email_code_title),
        ).assertDoesNotExist()
        composeTestRule.onNodeWithText(
            composeTestRule.activity.getString(LR.string.onboarding_setup_account_lead),
        ).assertDoesNotExist()
    }
}
