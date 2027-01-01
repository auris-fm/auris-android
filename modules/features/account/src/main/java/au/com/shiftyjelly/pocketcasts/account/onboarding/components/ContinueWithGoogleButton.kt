package au.com.shiftyjelly.pocketcasts.account.onboarding.components

import android.app.Activity
import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import au.com.shiftyjelly.pocketcasts.account.viewmodel.GoogleSignInButtonViewModel
import au.com.shiftyjelly.pocketcasts.account.viewmodel.GoogleSignInState
import au.com.shiftyjelly.pocketcasts.compose.buttons.RowOutlinedButton
import au.com.shiftyjelly.pocketcasts.compose.theme
import au.com.shiftyjelly.pocketcasts.models.type.Subscription
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingFlow
import au.com.shiftyjelly.pocketcasts.utils.Network
import au.com.shiftyjelly.pocketcasts.utils.extensions.isGooglePlayServicesAvailableSuccess
import com.google.android.gms.common.GoogleApiAvailability
import au.com.shiftyjelly.pocketcasts.images.R as IR
import au.com.shiftyjelly.pocketcasts.localization.R as LR

/**
 * Let the user sign into Auris with their Google account.
 * The One Tap for Android library is used. Sign in doesn't work when no Google accounts are set up on the device. In this case, fallback to the legacy Google Sign-In for Android.
 */
@Composable
fun ContinueWithGoogleButton(
    flow: OnboardingFlow?,
    onComplete: (GoogleSignInState, Subscription?) -> Unit,
    modifier: Modifier = Modifier,
    fontSize: TextUnit? = null,
    includePadding: Boolean = true,
    filled: Boolean = false,
    viewModel: GoogleSignInButtonViewModel? = null,
    label: String = stringResource(LR.string.onboarding_continue_with_google),
) {
    val activity = checkNotNull(LocalActivity.current)

    val availability = googleSignInAvailability(
        configured = GoogleSignInButtonViewModel.isGoogleSignInConfigured(Settings.GOOGLE_SIGN_IN_SERVER_CLIENT_ID),
        playServicesAvailable = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailableSuccess(activity),
    )
    GoogleSignInButtonFor(
        availability = availability,
        activity = activity,
        flow = flow,
        onComplete = onComplete,
        modifier = modifier,
        fontSize = fontSize,
        includePadding = includePadding,
        filled = filled,
        viewModel = viewModel,
        label = label,
    )
}

/**
 * Why the Google button stands the way it does on this screen. Whenever Google sign-in cannot
 * work (no client ID in the build, or no Play Services on the device) the button stays,
 * disabled, with the device note — the choice never silently disappears, and the same note is
 * truthful for both reasons (docs/specs/accounts.md#apps).
 */
internal enum class GoogleSignInAvailability { ENABLED, UNAVAILABLE }

internal fun googleSignInAvailability(configured: Boolean, playServicesAvailable: Boolean): GoogleSignInAvailability = if (configured && playServicesAvailable) GoogleSignInAvailability.ENABLED else GoogleSignInAvailability.UNAVAILABLE

/** Routes to the button's form from [GoogleSignInAvailability]; internal so tests can drive it. */
@Composable
internal fun GoogleSignInButtonFor(
    availability: GoogleSignInAvailability,
    activity: Activity,
    flow: OnboardingFlow?,
    onComplete: (GoogleSignInState, Subscription?) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    fontSize: TextUnit? = null,
    includePadding: Boolean = true,
    filled: Boolean = false,
    viewModel: GoogleSignInButtonViewModel? = null,
) {
    if (availability == GoogleSignInAvailability.UNAVAILABLE) {
        // Google sign-in cannot work here (no client ID in this build, or no Play Services on
        // the device): keep the button visible but disabled, with the device note, so the
        // choice does not vanish without explanation.
        GoogleSignInUnavailableButton(
            filled = filled,
            modifier = modifier,
            fontSize = fontSize,
            includePadding = includePadding,
        )
    } else {
        ConfiguredGoogleSignInButton(
            activity = activity,
            flow = flow,
            onComplete = onComplete,
            fontSize = fontSize,
            filled = filled,
            viewModel = viewModel ?: hiltViewModel(),
            includePadding = includePadding,
            label = label,
            modifier = modifier,
        )
    }
}

/** The Google button's normal path: this build has Google sign-in configured. */
@Composable
private fun ConfiguredGoogleSignInButton(
    activity: Activity,
    flow: OnboardingFlow?,
    onComplete: (GoogleSignInState, Subscription?) -> Unit,
    fontSize: TextUnit?,
    filled: Boolean,
    viewModel: GoogleSignInButtonViewModel,
    includePadding: Boolean,
    label: String,
    modifier: Modifier = Modifier,
) {
    val errorMessage = if (!Network.isConnected(activity)) {
        stringResource(LR.string.log_in_no_network)
    } else {
        stringResource(LR.string.onboarding_continue_with_google_error)
    }

    val showError = {
        Toast.makeText(activity, errorMessage, Toast.LENGTH_LONG).show()
    }

    // request legacy Google Sign-In and process the result
    val googleLegacySignInLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        viewModel.onGoogleLegacySignInResult(
            result = result,
            flow = flow,
            onSuccess = onComplete,
            onError = showError,
        )
    }

    val onSignInClick = {
        viewModel.startGoogleOneTapSignIn(
            flow = flow,
            onSuccess = onComplete,
            onError = showError,
            activity = activity,
            onLegacySignInIntent = {
                googleLegacySignInLauncher.launch(it)
            },
        )
    }

    if (filled) {
        // The setup design's primary slot: Google's dark-theme sign-in style (dark fill, white
        // text, the standard untinted G mark), which their branding rules allow.
        GoogleFilledButton(
            label = label,
            fontSize = fontSize,
            enabled = true,
            onClick = onSignInClick,
            modifier = modifier,
        )
        return
    }
    RowOutlinedButton(
        text = label,
        leadingIcon = painterResource(IR.drawable.google_g),
        tintIcon = false,
        border = BorderStroke(2.dp, MaterialTheme.theme.colors.primaryInteractive03),
        fontSize = fontSize,
        includePadding = includePadding,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.theme.colors.primaryText01),
        onClick = onSignInClick,
        modifier = modifier,
    )
}

/**
 * The filled Google button, shared by the enabled and disabled paths so the two can never
 * drift apart. The disabled form dims the fill and text and carries disabled semantics, so
 * TalkBack announces it as unavailable rather than just silent.
 */
@Composable
private fun GoogleFilledButton(
    label: String,
    fontSize: TextUnit?,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
        modifier = modifier
            .fillMaxWidth()
            .height(56.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF14263C).copy(alpha = if (enabled) 1f else 0.4f))
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { if (!enabled) disabled() },
    ) {
        Icon(
            painter = painterResource(IR.drawable.google_g),
            contentDescription = null,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(10.dp))
        Text(
            text = label,
            fontSize = fontSize ?: 16.sp,
            fontWeight = FontWeight.Bold,
            color = Color.White.copy(alpha = if (enabled) 1f else 0.7f),
        )
    }
}

/**
 * The Google button when Google sign-in cannot run in this build (no client ID configured, so
 * the button would otherwise vanish): shown disabled, with a note saying it is unavailable,
 * so the option does not silently disappear from step 4.
 */
@Composable
internal fun GoogleSignInUnavailableButton(
    filled: Boolean,
    modifier: Modifier = Modifier,
    includePadding: Boolean = true,
    fontSize: TextUnit? = null,
) {
    val label = stringResource(LR.string.onboarding_continue_with_google)
    Column(modifier = modifier) {
        if (filled) {
            GoogleFilledButton(
                label = label,
                fontSize = fontSize,
                enabled = false,
                onClick = {},
            )
        } else {
            // The real outlined button, disabled: one composable for both paths so the outlined
            // form cannot drift from the enabled one.
            RowOutlinedButton(
                text = label,
                leadingIcon = painterResource(IR.drawable.google_g),
                tintIcon = false,
                enabled = false,
                border = BorderStroke(2.dp, MaterialTheme.theme.colors.primaryInteractive03.copy(alpha = 0.5f)),
                fontSize = fontSize,
                includePadding = includePadding,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.theme.colors.primaryText01.copy(alpha = 0.5f)),
                onClick = {},
                modifier = Modifier,
            )
        }
        Text(
            text = stringResource(LR.string.onboarding_continue_with_google_unavailable),
            fontSize = 13.sp,
            color = MaterialTheme.theme.colors.primaryText02,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp),
        )
    }
}
