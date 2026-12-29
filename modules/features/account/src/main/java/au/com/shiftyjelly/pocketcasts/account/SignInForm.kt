package au.com.shiftyjelly.pocketcasts.account

import au.com.shiftyjelly.pocketcasts.account.viewmodel.SignInError
import au.com.shiftyjelly.pocketcasts.account.viewmodel.SignInState
import au.com.shiftyjelly.pocketcasts.account.viewmodel.SignInViewModel

/** The view state of the emailed-code sign-in form, kept out of the composables that render it. */
internal data class SignInForm(
    val isEmailInvalid: Boolean = false,
    val isCodeInvalid: Boolean = false,
    val isLoading: Boolean = false,
    val isProgressVisible: Boolean = false,
    val errorText: String? = null,
)

internal fun applySignInState(form: SignInForm, state: SignInState): SignInForm = when (state) {
    is SignInState.Empty -> form.copy(
        isEmailInvalid = false,
        isCodeInvalid = false,
        isLoading = false,
        isProgressVisible = false,
    )

    is SignInState.Failure -> form.copy(
        isEmailInvalid = state.errors.contains(SignInError.INVALID_EMAIL),
        isCodeInvalid = state.errors.contains(SignInError.INVALID_CODE),
        isLoading = false,
        isProgressVisible = false,
    )

    is SignInState.Loading -> form.copy(
        errorText = form.errorText?.let { "" },
        isEmailInvalid = false,
        isCodeInvalid = false,
        isLoading = true,
        isProgressVisible = true,
    )

    is SignInState.Success -> form.copy(isProgressVisible = false)
}

// Whether the sign-in form can be submitted: on the code step a full code that is not known to
// be wrong; on the email step an email that the user typed and that is not known to be wrong.
// An empty field is never valid - the form starts out with no errors, so "not invalid" alone
// would let Done start a request with nothing in it.
internal fun isSignInFormValid(
    step: SignInViewModel.Step?,
    form: SignInForm,
    email: String,
    code: String,
): Boolean = when (step) {
    SignInViewModel.Step.Code -> !form.isCodeInvalid && code.length == SignInViewModel.CODE_LENGTH
    else -> !form.isEmailInvalid && email.isNotBlank()
}
