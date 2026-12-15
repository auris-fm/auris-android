package au.com.shiftyjelly.pocketcasts.account.onboarding

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import au.com.shiftyjelly.pocketcasts.compose.bars.SystemBarsStyles
import au.com.shiftyjelly.pocketcasts.compose.components.TextH10
import au.com.shiftyjelly.pocketcasts.compose.components.TextP40
import au.com.shiftyjelly.pocketcasts.compose.buttons.RowButton
import au.com.shiftyjelly.pocketcasts.compose.buttons.RowTextButton
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.settings.voice.MicRequestDecision
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import au.com.shiftyjelly.pocketcasts.localization.R as L10nR

/**
 * Holds the microphone policy state for the intro's step 3.
 */
@HiltViewModel
class OnboardingMicPrivacyViewModel @Inject constructor(
    private val settings: Settings,
) : ViewModel() {
    fun isGranted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun declinedOnce(): Boolean = settings.voiceControlMicDeclinedOnce.value

    fun rationale(context: Context): Boolean =
        (context as? androidx.activity.ComponentActivity)
            ?.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO) == true

    fun record(result: MicRequestDecision.ResultOutcome) {
        when (result) {
            MicRequestDecision.RecordDecline -> settings.voiceControlMicDeclinedOnce.set(true, updateModifiedAt = false)
            MicRequestDecision.ClearDecline -> {
                settings.voiceControlMicDeclinedOnce.set(false, updateModifiedAt = false)
                // A grant in step 3 turns voice on.
                settings.voiceControlUserDisabled.set(false, updateModifiedAt = false)
            }
            MicRequestDecision.NothingToRecord -> Unit
        }
    }

    /** "Not now": no prompt, voice stays off until enabled in Settings. */
    fun notNow() {
        settings.voiceControlUserDisabled.set(true, updateModifiedAt = false)
    }
}

/**
 * Step 3 of the intro flow: microphone & privacy. It says three things —
 * speech is recognised on the phone; a question that needs the cloud sends
 * its text and what is playing, never audio; and voice works with earbuds or
 * a headset in. The continue action raises the system microphone prompt,
 * routed through [MicRequestDecision] with the persisted decline record.
 * "Not now" skips the prompt; voice then stays off until the user turns it on
 * in Settings → Voice Control, which asks then. Either way the flow moves on.
 */
@Composable
fun OnboardingMicPrivacyPage(
    onNext: () -> Unit,
    onUpdateSystemBars: (SystemBarsStyles) -> Unit,
    viewModel: OnboardingMicPrivacyViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        viewModel.record(
            MicRequestDecision.onPermissionResult(
                granted = granted,
                rationaleNow = viewModel.rationale(context),
            ),
        )
        onNext()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp),
    ) {
        // Weighted spacers above and below balance the content vertically
        // like the other onboarding screens (review round 2).
        Spacer(Modifier.weight(1f))
        // Styled like the other intro steps: H10 title in the normal text
        // colour, body paragraphs in the normal text colour, content balanced
        // vertically (review of the first device run).
        TextH10(
            text = stringResource(L10nR.string.onboarding_mic_privacy_title),
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .fillMaxWidth(),
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(32.dp))
        TextP40(stringResource(L10nR.string.onboarding_mic_privacy_on_device))
        Spacer(Modifier.height(16.dp))
        TextP40(stringResource(L10nR.string.onboarding_mic_privacy_cloud))
        Spacer(Modifier.height(16.dp))
        TextP40(stringResource(L10nR.string.onboarding_mic_privacy_earbuds))

        Spacer(Modifier.weight(1f))

        RowButton(
            text = stringResource(L10nR.string.onboarding_mic_privacy_continue),
            onClick = {
                val grantedNow = viewModel.isGranted(context)
                when (
                    MicRequestDecision.onToggle(
                        checked = true,
                        granted = grantedNow,
                        rationale = viewModel.rationale(context),
                        declinedOnce = viewModel.declinedOnce(),
                    )
                ) {
                    MicRequestDecision.SystemDialog -> permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    MicRequestDecision.AppSettingsPage -> context.startActivity(
                        Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                            .setData(android.net.Uri.fromParts("package", context.packageName, null))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                    MicRequestDecision.None -> onNext()
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
        ) {
            RowTextButton(
                text = stringResource(L10nR.string.not_now),
                onClick = {
                    viewModel.notNow()
                    onNext()
                },
            )
        }
        Spacer(Modifier.height(24.dp))
    }
}
