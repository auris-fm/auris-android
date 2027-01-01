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
import au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingFlow
import au.com.shiftyjelly.pocketcasts.utils.Network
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

    val showContinueWithGoogleButton = GoogleSignInButtonViewModel.showContinueWithGoogleButton(activity)
    if (!showContinueWithGoogleButton) {
        // No Google client ID (a local build without the secret) or no Play Services: keep the
        // button visible but disabled, with a note saying why, so the option does not vanish
        // without explanation.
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

    val onClick = onSignInClick
    if (filled) {
        // The setup design's primary slot: Google's dark-theme sign-in style (dark fill, white
        // text, the standard untinted G mark), which their branding rules allow.
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
            modifier = modifier
                .fillMaxWidth()
                .height(56.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFF14263C))
                .clickable(onClick = onClick),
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
                color = Color.White,
            )
        }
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
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xFF14263C).copy(alpha = 0.4f)),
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
                    color = Color.White.copy(alpha = 0.7f),
                )
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
                modifier = Modifier
                    .then(if (includePadding) Modifier.padding(16.dp) else Modifier)
                    .fillMaxWidth()
                    .height(48.dp)
                    .clip(RoundedCornerShape(12.dp)),
            ) {
                Icon(
                    painter = painterResource(IR.drawable.google_g),
                    contentDescription = null,
                    tint = MaterialTheme.theme.colors.primaryText01.copy(alpha = 0.5f),
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = label,
                    fontSize = fontSize ?: 16.sp,
                    color = MaterialTheme.theme.colors.primaryText01.copy(alpha = 0.5f),
                )
            }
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
