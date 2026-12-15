package au.com.shiftyjelly.pocketcasts.account

import android.content.res.Configuration
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.livedata.observeAsState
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
                    isFormValid = when (step) {
                        SignInViewModel.Step.Code -> !form.isCodeInvalid && code.length == SignInViewModel.CODE_LENGTH
                        else -> !form.isEmailInvalid
                    },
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
            when (it) {
                is SignInState.Empty -> {
                    updateForm(invalidEmail = false, invalidCode = false, loading = false)
                }

                is SignInState.Failure -> {
                    form = form.copy(isProgressVisible = false)

                    val invalidEmail = it.errors.contains(SignInError.INVALID_EMAIL)
                    val invalidCode = it.errors.contains(SignInError.INVALID_CODE)
                    val serverFail = it.errors.contains(SignInError.SERVER)

                    updateForm(invalidEmail, invalidCode, loading = false)

                    if (serverFail) {
                        val error = it.message ?: "Check your connection and try again"
                        form = form.copy(errorText = error)
                        viewModel.clearServerError()
                    }
                }

                is SignInState.Loading -> {
                    form = form.copy(errorText = form.errorText?.let { "" }, isProgressVisible = true)

                    updateForm(invalidEmail = false, invalidCode = false, loading = true)
                }

                is SignInState.Success -> {
                    form = form.copy(isProgressVisible = false)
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

private data class SignInForm(
    val isEmailInvalid: Boolean = false,
    val isCodeInvalid: Boolean = false,
    val isLoading: Boolean = false,
    val isProgressVisible: Boolean = false,
    val errorText: String? = null,
)
