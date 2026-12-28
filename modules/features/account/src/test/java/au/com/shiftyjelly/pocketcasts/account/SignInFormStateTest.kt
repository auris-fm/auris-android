package au.com.shiftyjelly.pocketcasts.account

import au.com.shiftyjelly.pocketcasts.account.viewmodel.SignInError
import au.com.shiftyjelly.pocketcasts.account.viewmodel.SignInState
import au.com.shiftyjelly.pocketcasts.account.viewmodel.SignInViewModel
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The form fields each sign-in state produces. The red case: after a code is sent (Loading sets
 * the progress indicator), returning to Empty must clear it — the code step's only button keeps
 * spinning otherwise.
 */
class SignInFormStateTest {
    private val loading = SignInForm(isProgressVisible = true, isLoading = true)

    @Test
    fun `loading shows the progress indicator`() {
        val form = applySignInState(SignInForm(), SignInState.Loading)

        assertTrue(form.isProgressVisible)
        assertTrue(form.isLoading)
    }

    @Test
    fun `returning to empty after a sent code clears the progress indicator`() {
        val form = applySignInState(loading, SignInState.Empty)

        assertFalse(form.isProgressVisible)
        assertFalse(form.isLoading)
    }

    @Test
    fun `failure clears the progress indicator and keeps the field errors`() {
        val form = applySignInState(
            loading,
            SignInState.Failure(errors = mutableSetOf(SignInError.INVALID_CODE), message = null),
        )

        assertFalse(form.isProgressVisible)
        assertFalse(form.isLoading)
        assertTrue(form.isCodeInvalid)
    }

    @Test
    fun `an empty email never passes the email step - both sign-in screens share this rule`() {
        val form = applySignInState(SignInForm(), SignInState.Empty)

        assertFalse(isSignInFormValid(SignInViewModel.Step.Email, form, email = "", code = ""))
        assertFalse("whitespace is not an address either", isSignInFormValid(SignInViewModel.Step.Email, form, email = "   ", code = ""))
        assertTrue(isSignInFormValid(SignInViewModel.Step.Email, form, email = "listener@example.com", code = ""))
    }

    @Test
    fun `an invalid email fails the email step however full it looks`() {
        val form = SignInForm(isEmailInvalid = true)

        assertFalse(isSignInFormValid(SignInViewModel.Step.Email, form, email = "listener@example.com", code = ""))
    }

    @Test
    fun `the code step needs the full code and no known error`() {
        val form = SignInForm()

        assertFalse(isSignInFormValid(SignInViewModel.Step.Code, form, email = "listener@example.com", code = "12345"))
        assertTrue(isSignInFormValid(SignInViewModel.Step.Code, form, email = "listener@example.com", code = "123456"))
        assertFalse(isSignInFormValid(SignInViewModel.Step.Code, SignInForm(isCodeInvalid = true), email = "listener@example.com", code = "123456"))
    }

    @Test
    fun `success clears the progress indicator`() {
        val form = applySignInState(loading, SignInState.Success)

        assertFalse(form.isProgressVisible)
    }
}
