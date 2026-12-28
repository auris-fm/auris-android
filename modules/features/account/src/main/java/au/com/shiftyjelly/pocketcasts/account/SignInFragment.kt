package au.com.shiftyjelly.pocketcasts.account

import android.content.res.Configuration
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.fragment.app.viewModels
import androidx.navigation.fragment.findNavController
import au.com.shiftyjelly.pocketcasts.account.viewmodel.SignInError
import au.com.shiftyjelly.pocketcasts.account.viewmodel.SignInState
import au.com.shiftyjelly.pocketcasts.account.viewmodel.SignInViewModel
import au.com.shiftyjelly.pocketcasts.compose.AppTheme
import au.com.shiftyjelly.pocketcasts.compose.extensions.contentWithoutConsumedInsets
import au.com.shiftyjelly.pocketcasts.utils.Util
import au.com.shiftyjelly.pocketcasts.views.fragments.BaseFragment
import au.com.shiftyjelly.pocketcasts.views.helper.UiUtil
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class SignInFragment : BaseFragment() {

    private val viewModel: SignInViewModel by viewModels()
    private var form by mutableStateOf(SignInForm())

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?) = contentWithoutConsumedInsets {
        AppTheme(theme.activeTheme) {
            val isCar = Util.isCarUiMode(requireContext())
            val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
            val form = form
            var email by rememberSaveable { mutableStateOf("") }
            var code by rememberSaveable { mutableStateOf("") }
            val step by viewModel.step.observeAsState()
            LaunchedEffect(Unit) {
                if (email.isNotEmpty()) viewModel.updateEmail(email)
                if (code.isNotEmpty()) viewModel.updateCode(code)
            }
            SignInPage(
                state = SignInPageState(
                    isCar = isCar,
                    isLandscape = isLandscape,
                    email = email,
                    code = code,
                    isCodeStep = step == SignInViewModel.Step.Code,
                    isEmailValid = !form.isEmailInvalid,
                    isFormValid = isSignInFormValid(step, form, email, code),
                    isLoading = form.isLoading,
                    isProgressVisible = form.isProgressVisible,
                    errorText = form.errorText,
                ),
                onEmailChange = {
                    email = it
                    viewModel.updateEmail(it)
                },
                onCodeChange = {
                    code = it
                    viewModel.updateCode(it)
                },
                onSignInClick = {
                    if (step == SignInViewModel.Step.Code) signIn() else requestCode()
                },
                onChangeEmailClick = {
                    code = ""
                    viewModel.backToEmail()
                },
                onResendClick = {
                    // A resend mints a new code and invalidates the one already typed.
                    code = ""
                    requestCode()
                },
            )
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        form = SignInForm()

        viewModel.clearValues()

        viewModel.signInState.observe(viewLifecycleOwner) {
            form = applySignInState(form, it)

            when (it) {
                is SignInState.Failure -> {
                    val serverFail = it.errors.contains(SignInError.SERVER)

                    if (serverFail) {
                        val error = it.message ?: "Check your connection and try again"
                        form = form.copy(errorText = error)
                        viewModel.clearServerError()
                    }
                }

                is SignInState.Empty -> Unit

                is SignInState.Loading -> Unit

                is SignInState.Success -> {
                    if (findNavController().graph.startDestinationId == R.id.promoCodeFragment) {
                        findNavController().popBackStack(R.id.promoCodeFragment, false)
                    } else {
                        activity?.finish()
                    }
                }
            }
        }
    }

    private fun signIn() {
        val view = view ?: return
        form = form.copy(isProgressVisible = true)
        UiUtil.hideKeyboard(view)
        viewModel.signIn()
    }

    private fun requestCode() {
        val view = view ?: return
        form = form.copy(isProgressVisible = true)
        UiUtil.hideKeyboard(view)
        viewModel.requestCode()
    }

    override fun onPause() {
        super.onPause()

        val view = view ?: return
        UiUtil.hideKeyboard(view)
    }

    private fun updateForm(invalidEmail: Boolean, invalidCode: Boolean, loading: Boolean) {
        form = form.copy(isEmailInvalid = invalidEmail, isCodeInvalid = invalidCode, isLoading = loading)
    }
}

/**
 * The sign-in form's fields for each sign-in state, so a state the screen re-visits (Empty after
 * a sent code) leaves no spinner behind: every terminal state clears the progress indicator.
 */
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

/**
 * Whether the sign-in form can be submitted: on the code step a full code that is not known to
 * be wrong; on the email step an email that the user typed and that is not known to be wrong.
 * An empty field is never valid — the form starts out with no errors, so "not invalid" alone
 * would let Done start a request with nothing in it.
 */
internal fun isSignInFormValid(
    step: SignInViewModel.Step?,
    form: SignInForm,
    email: String,
    code: String,
): Boolean = when (step) {
    SignInViewModel.Step.Code -> !form.isCodeInvalid && code.length == SignInViewModel.CODE_LENGTH
    else -> !form.isEmailInvalid && email.isNotBlank()
}

internal data class SignInForm(
    val isEmailInvalid: Boolean = false,
    val isCodeInvalid: Boolean = false,
    val isLoading: Boolean = false,
    val isProgressVisible: Boolean = false,
    val errorText: String? = null,
)
