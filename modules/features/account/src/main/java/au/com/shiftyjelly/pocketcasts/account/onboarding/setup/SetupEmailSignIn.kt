package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import au.com.shiftyjelly.pocketcasts.account.SignInForm
import au.com.shiftyjelly.pocketcasts.account.SignInPage
import au.com.shiftyjelly.pocketcasts.account.SignInPageState
import au.com.shiftyjelly.pocketcasts.account.applySignInState
import au.com.shiftyjelly.pocketcasts.account.viewmodel.SignInError
import au.com.shiftyjelly.pocketcasts.account.viewmodel.SignInState
import au.com.shiftyjelly.pocketcasts.account.viewmodel.SignInViewModel
import au.com.shiftyjelly.pocketcasts.localization.R as L10nR
import au.com.shiftyjelly.pocketcasts.utils.Util

/**
 * Setup step 4's email sign-in: the account module's [SignInPage] (the email, then the emailed
 * six-digit code) hosted inside setup, driving the account module's [SignInViewModel]. Signing
 * in ends setup: [onSignedIn] hands back to the tail, which exits into the app.
 */
@Composable
internal fun SetupEmailSignIn(
    onSignedIn: () -> Unit,
    viewModel: SignInViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val connectionError = stringResource(L10nR.string.onboarding_setup_sign_in_connection_error)
    var form by remember { mutableStateOf(SignInForm()) }
    var email by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }
    val step by viewModel.step.observeAsState()
    val signInState by viewModel.signInState.observeAsState()

    LaunchedEffect(Unit) {
        viewModel.clearValues()
    }

    LaunchedEffect(signInState) {
        val state = signInState ?: return@LaunchedEffect
        form = applySignInState(form, state)
        when (state) {
            is SignInState.Success -> onSignedIn()
            is SignInState.Failure -> {
                if (state.errors.contains(SignInError.SERVER)) {
                    form = form.copy(errorText = state.message ?: connectionError)
                    viewModel.clearServerError()
                }
            }
            is SignInState.Empty -> Unit
            is SignInState.Loading -> Unit
        }
    }

    SignInPage(
        state = SignInPageState(
            isCar = Util.isCarUiMode(context),
            isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE,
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
            if (step == SignInViewModel.Step.Code) {
                form = form.copy(isProgressVisible = true)
                viewModel.signIn()
            } else {
                form = form.copy(isProgressVisible = true)
                viewModel.requestCode()
            }
        },
        onChangeEmailClick = {
            code = ""
            viewModel.backToEmail()
        },
        onResendClick = {
            // A resend mints a new code and invalidates the one already typed.
            code = ""
            form = form.copy(isProgressVisible = true)
            viewModel.requestCode()
        },
    )
}
