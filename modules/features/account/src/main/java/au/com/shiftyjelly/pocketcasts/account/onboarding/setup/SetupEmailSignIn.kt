package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import au.com.shiftyjelly.pocketcasts.account.SignInForm
import au.com.shiftyjelly.pocketcasts.account.SignInPage
import au.com.shiftyjelly.pocketcasts.account.SignInPageState
import au.com.shiftyjelly.pocketcasts.account.applySignInState
import au.com.shiftyjelly.pocketcasts.account.isSignInFormValid
import au.com.shiftyjelly.pocketcasts.account.viewmodel.SignInError
import au.com.shiftyjelly.pocketcasts.account.viewmodel.SignInState
import au.com.shiftyjelly.pocketcasts.account.viewmodel.SignInViewModel
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupStep
import au.com.shiftyjelly.pocketcasts.utils.Util
import au.com.shiftyjelly.pocketcasts.localization.R as L10nR

/**
 * Setup step 4's email sign-in: the account module's [SignInPage] (the email, then the emailed
 * six-digit code) hosted inside setup, driving the account module's [SignInViewModel]. The page
 * keeps the setup chrome — step meter, the mark and the "Sign in with email" prompt — like every
 * other step. Signing in ends setup: [onSignedIn] hands back to the tail, which exits into the
 * app. Back leaves the page: from the code step to the email field, from the email step to step 4
 * ([onBack]).
 */
@Composable
internal fun SetupEmailSignIn(
    onSignedIn: () -> Unit,
    onBack: () -> Unit,
    isSetup: Boolean,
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

    // In setup the page sits in the setup chrome like every step (the chrome carries the
    // status-bar and screen insets, the page only stays clear of the keyboard) and carries the
    // setup header. Every other entry — the signed-out flows — shows no chrome and no setup
    // header: SignInPage paints the page with its own background, bare off.
    val page: @Composable (Modifier) -> Unit = { pageModifier ->
        SignInPage(
            state = SignInPageState(
                isCar = Util.isCarUiMode(context),
                isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE,
                email = email,
                code = code,
                isCodeStep = onCodeStep,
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
            modifier = pageModifier,
            header = if (isSetup) {
                {
                    SetupHeadline(text = stringResource(L10nR.string.sign_in_email_code_title))
                    SetupBodyText(
                        text = stringResource(L10nR.string.onboarding_setup_account_lead),
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
            } else {
                null
            },
            bare = isSetup,
        )
    }
    if (isSetup) {
        SetupChrome(stepNumber = SetupStep.Account.number, stepCount = SetupStep.count, modifier = modifier) {
            page(Modifier.fillMaxSize().imePadding())
        }
    } else {
        // Outside the chrome nothing else insets the page: the activity is
        // edge-to-edge, so the status bar has to be padded here or the email
        // field draws under it.
        page(
            modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.statusBars)
                .imePadding(),
        )
    }
}
