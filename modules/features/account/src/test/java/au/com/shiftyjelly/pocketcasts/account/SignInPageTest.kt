package au.com.shiftyjelly.pocketcasts.account

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasImeAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.input.ImeAction
import au.com.shiftyjelly.pocketcasts.compose.AppTheme
import au.com.shiftyjelly.pocketcasts.ui.theme.Theme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/**
 * Robolectric runs this class with native graphics: the layout tests measure label widths, and
 * the legacy mode measures every label at one narrow width, which hides a misalignment of the
 * code step's two actions.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SignInPageTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    private val clicks = mutableListOf<String>()

    @Test
    fun `the email step asks for a code, and offers no password reset`() {
        setContent(SignInPageState(isCar = false, isLandscape = false, email = "test@example.com", isEmailValid = true, isFormValid = true, isLoading = false, isProgressVisible = false, errorText = "Could not send the code"))

        composeTestRule.onNodeWithText("Could not send the code").assertExists()
        composeTestRule.onNodeWithText("Continue with email").assertIsEnabled().performClick()

        assertEquals(listOf("requestCode"), clicks)
        // There is no password to reset and no separate sign-up, so the link is gone from the screen.
        composeTestRule.onAllNodesWithText("I forgot my password").assertCountEquals(0)
    }

    @Test
    fun `the code step accepts six digits and signs in`() {
        setContent(
            SignInPageState(
                isCar = false,
                isLandscape = false,
                email = "test@example.com",
                code = "",
                isCodeStep = true,
                isEmailValid = true,
                isFormValid = false,
                isLoading = false,
                isProgressVisible = false,
                errorText = null,
            ),
        )

        // The code step names the address the code goes to.
        // The wording names the code length and its lifetime, so the user can tell how long
        // the wait is without guessing.
        composeTestRule.onNodeWithText("If test@example.com can receive mail, we've sent a 6-digit code. It's valid for 10 minutes.").assertExists()
        composeTestRule.onNode(hasImeAction(ImeAction.Done)).assertIsFocused().performTextInput("123456")
        composeTestRule.onNode(hasImeAction(ImeAction.Done)).performImeAction()

        assertEquals(listOf("code:123456", "signIn"), clicks)
    }

    @Test
    fun `the keyboard's done on an empty code does not sign in`() {
        setContent(
            SignInPageState(
                isCar = false,
                isLandscape = false,
                email = "test@example.com",
                code = "",
                isCodeStep = true,
                isEmailValid = true,
                isFormValid = false,
                isLoading = false,
                isProgressVisible = false,
                errorText = null,
            ),
        )

        // The button is disabled for an empty code; the keyboard's Done has to follow the same
        // rule, or the page shows a spinner the view model never clears.
        composeTestRule.onNode(hasImeAction(ImeAction.Done)).performImeAction()

        assertEquals(emptyList<String>(), clicks)
    }

    @Test
    fun `the keyboard's done on an invalid email does not request a code`() {
        setContent(
            SignInPageState(
                isCar = false,
                isLandscape = false,
                email = "not an email",
                isEmailValid = false,
                isFormValid = false,
                isLoading = false,
                isProgressVisible = false,
                errorText = null,
            ),
        )

        composeTestRule.onNode(hasImeAction(ImeAction.Done)).performImeAction()

        assertEquals(emptyList<String>(), clicks)
    }

    @Test
    fun `the code step can go back to the email field`() {
        setContent(
            SignInPageState(
                isCar = false,
                isLandscape = false,
                email = "test@example.com",
                isCodeStep = true,
                isEmailValid = true,
                isFormValid = true,
                isLoading = false,
                isProgressVisible = false,
                errorText = null,
            ),
        )

        composeTestRule.onNodeWithText("Use a different email").performClick()

        assertEquals(listOf("changeEmail"), clicks)
    }

    @Test
    fun `the code step can resend the code`() {
        setContent(
            SignInPageState(
                isCar = false,
                isLandscape = false,
                email = "test@example.com",
                isCodeStep = true,
                isEmailValid = true,
                isFormValid = false,
                isLoading = false,
                isProgressVisible = false,
                errorText = null,
            ),
        )

        composeTestRule.onNodeWithText("Resend code").performClick()

        assertEquals(listOf("resend"), clicks)
    }

    @Test
    fun `the code step's two text actions share a centre line`() {
        setContent(
            SignInPageState(
                isCar = false,
                isLandscape = false,
                email = "test@example.com",
                isCodeStep = true,
                isEmailValid = true,
                isFormValid = false,
                isLoading = false,
                isProgressVisible = false,
                errorText = null,
            ),
        )

        // Each button wraps its own label, so centring them as a column is what puts the
        // narrower "Resend code" on the same centre line as "Use a different email".
        val resendCentre = composeTestRule.onNodeWithText("Resend code").fetchSemanticsNode().boundsInRoot.center.x
        val changeCentre = composeTestRule.onNodeWithText("Use a different email").fetchSemanticsNode().boundsInRoot.center.x

        assertEquals(changeCentre, resendCentre, 1f)
    }

    @Test
    fun `invalid form disables sign in and car shows the title`() {
        setContent(SignInPageState(isCar = true, isLandscape = true, email = "", isEmailValid = false, isFormValid = false, isLoading = false, isProgressVisible = false, errorText = null))

        // The email step's button, not a "Sign in" title: the title text is unchanged from the car
        // layout, but the submit label is now the email step's own.
        composeTestRule.onNodeWithText("Continue with email").assertIsNotEnabled().performClick()

        assertEquals(emptyList<String>(), clicks)
    }

    private fun setContent(state: SignInPageState) {
        composeTestRule.setContent {
            var pageState by remember { mutableStateOf(state) }
            AppTheme(Theme.ThemeType.LIGHT) {
                SignInPage(
                    state = pageState,
                    onEmailChange = {
                        clicks += "email:$it"
                        pageState = pageState.copy(email = it)
                    },
                    onCodeChange = {
                        clicks += "code:$it"
                        // The page's caller computes validity from the fields; mirror that so typing
                        // a full code makes the page submittable.
                        pageState = pageState.copy(code = it, isFormValid = it.length == 6)
                    },
                    // The page's one primary action: requesting a code on the email step, signing in
                    // on the code step. The test records which it was so a mix-up is visible.
                    onSignInClick = { clicks += if (pageState.isCodeStep) "signIn" else "requestCode" },
                    onResendClick = { clicks += "resend" },
                    onChangeEmailClick = { clicks += "changeEmail" },
                )
            }
        }
    }
}
