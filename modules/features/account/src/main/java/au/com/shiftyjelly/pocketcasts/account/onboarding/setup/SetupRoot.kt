package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import android.Manifest
import android.animation.ValueAnimator
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import au.com.shiftyjelly.pocketcasts.localization.R as L10nR
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupStep

/**
 * First-run setup: the opening (once per install), then steps 1–4 under the shared chrome.
 * The account step is the last one: completing it exits into the app (the
 * player opens) through [onTail].
 */
@Composable
fun SetupRoot(
    onTail: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: SetupViewModel = hiltViewModel(),
) {
    val currentOnTail by rememberUpdatedState(onTail)
    val reduceMotion = !ValueAnimator.areAnimatorsEnabled()

    if (viewModel.showingOpening) {
        SetupOpening(
            shouldPlayVideo = !reduceMotion,
            onEnd = viewModel::openingEnded,
            modifier = modifier,
        )
        return
    }

    when (val step = viewModel.step) {
        SetupStep.Headset -> {
            val externalMicrophoneName by viewModel.externalMicrophoneName.collectAsState()
            SetupChrome(stepNumber = step.number, stepCount = SetupStep.count, eyebrow = stringResource(L10nR.string.onboarding_setup_eyebrow_headset), modifier = modifier) {
                SetupHeadsetStep(
                    externalMicrophoneName = externalMicrophoneName,
                    offerShows = viewModel.offerShows,
                    offerLanguages = viewModel.offerLanguages,
                    onChooseLanguage = viewModel::chooseLanguage,
                    onContinue = viewModel::continueFromHeadset,
                    onListenWithoutVoice = viewModel::listenWithoutVoice,
                )
            }
        }

        SetupStep.Microphone -> {
            val permissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission(),
            ) { granted ->
                viewModel.microphoneResolved(granted)
            }
            SetupChrome(stepNumber = step.number, stepCount = SetupStep.count, eyebrow = stringResource(L10nR.string.onboarding_setup_eyebrow_microphone), modifier = modifier) {
                SetupMicrophoneStep(
                    onAllowTap = {
                        if (viewModel.microphoneAllowTapped()) {
                            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    },
                )
            }
        }

        SetupStep.WakeWord -> {
            val externalMicrophoneName by viewModel.externalMicrophoneName.collectAsState()
            SetupChrome(
                stepNumber = step.number,
                stepCount = SetupStep.count,
                eyebrow = if (viewModel.didHearYou) {
                    stringResource(L10nR.string.onboarding_setup_eyebrow_heard)
                } else {
                    stringResource(L10nR.string.onboarding_setup_eyebrow_wake_word)
                },
                modifier = modifier,
            ) {
                SetupWakeWordStep(
                    externalMicrophoneName = externalMicrophoneName,
                    didHearYou = viewModel.didHearYou,
                    retryHintShown = viewModel.retryHintShown,
                    showsListeningWave = viewModel.showsListeningWave,
                    downloadReady = viewModel.wakeWordDownloadReady,
                    downloadPercent = viewModel.wakeWordDownloadPercent,
                    onContinue = viewModel::continueFromWakeWord,
                    reduceMotion = reduceMotion,
                )
            }
        }

        // Setup ends at the account step for now: reaching it hands off to
        // the player (the account screen itself lands with the sign-in work).
        SetupStep.Account -> {
            LaunchedEffect(step) { currentOnTail() }
        }
    }
}
