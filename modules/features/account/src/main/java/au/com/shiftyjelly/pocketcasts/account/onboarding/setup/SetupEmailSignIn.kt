package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import au.com.shiftyjelly.pocketcasts.account.SignInForm
import au.com.shiftyjelly.pocketcasts.account.SignInPage
import au.com.shiftyjelly.pocketcasts.account.SignInPageState
import au.com.shiftyjelly.pocketcasts.account.applySignInState
import au.com.shiftyjelly.pocketcasts.account.isSignInFormValid
import au.com.shiftyjelly.pocketcasts.account.viewmodel.SignInError
import au.com.shiftyjelly.pocketcasts.account.viewmodel.SignInState
import au.com.shiftyjelly.pocketcasts.account.viewmodel.SignInViewModel
import au.com.shiftyjelly.pocketcasts.utils.Util
import au.com.shiftyjelly.pocketcasts.localization.R as L10nR

/**
 * Setup step 4's email sign-in: the account module's [SignInPage] (the email, then the emailed
 * six-digit code) hosted inside setup, driving the account module's [SignInViewModel]. Signing
 * in ends setup: [onSignedIn] hands back to the tail, which exits into the app. Back leaves the
 * page: from the code step to the email field, from the email step to step 4 ([onBack]).
 */
@Composable
internal fun SetupEmailSignIn(
    onSignedIn: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: SignInViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val connectionError = stringResource(L10nR.string.onboarding_setup_sign_in_connection_error)
    var form by remember { mutableStateOf(SignInForm()) }
    var email by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }
    val step by viewModel.step.observeAsState()
    val signInState by viewModel.signInState.observeAsState()
    val onCodeStep = step == SignInViewModel.Step.Code
    // The success effect restarts when the sign-in state changes; it reads the caller's callback
    // through rememberUpdatedState so a recomposition that hands in a new lambda does not restart it.
    val currentOnSignedIn by rememberUpdatedState(onSignedIn)

    LaunchedEffect(Unit) {
        viewModel.clearValues()
    }

    LaunchedEffect(signInState) {
        val state = signInState ?: return@LaunchedEffect
        form = applySignInState(form, state)
        when (state) {
            is SignInState.Success -> currentOnSignedIn()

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

    // Back from the code step returns to the email field: the code belongs to the address just
    // typed. Back from the email step leaves the page for step 4.
    BackHandler {
        if (onCodeStep) {
            code = ""
            viewModel.backToEmail()
        } else {
            onBack()
        }
    }

    // The page fills the window edge to edge like the setup chrome: the page draws behind the
    // status bar and the keyboard, and its content stays clear of both.
    SignInPage(
        state = SignInPageState(
            isCar = Util.isCarUiMode(context),
            isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE,
            email = email,
            code = code,
            isCodeStep = onCodeStep,
            isEmailValid = !form.isEmailInvalid,
            isFormValid = when (step) {
                SignInViewModel.Step.Code -> !form.isCodeInvalid && code.length == SignInViewModel.CODE_LENGTH

                // An empty field is not a valid email: the form only becomes valid once the user
                // has actually typed one, so Done cannot start a request with nothing in it.
                else -> !form.isEmailInvalid && email.isNotBlank()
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
            if (onCodeStep) {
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
        modifier = modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.statusBars)
            .imePadding(),
    )
}
