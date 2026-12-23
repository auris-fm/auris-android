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
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupStep

/**
 * First-run setup: the opening (once per install), then steps 1–5 under the shared chrome.
 * Step 5 is not built yet; from the account step on, the flow hands off to the interim tail
 * (recommendations → sign in → into the app).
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
            SetupChrome(stepNumber = step.number, stepCount = SetupStep.count, modifier = modifier) {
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
            SetupChrome(stepNumber = step.number, stepCount = SetupStep.count, modifier = modifier) {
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
            SetupChrome(stepNumber = step.number, stepCount = SetupStep.count, modifier = modifier) {
                SetupWakeWordStep(
                    externalMicrophoneName = externalMicrophoneName,
                    didHearYou = viewModel.didHearYou,
                    retryHintShown = viewModel.retryHintShown,
                    showsListeningWave = viewModel.showsListeningWave,
                    reduceMotion = reduceMotion,
                )
            }
        }

        SetupStep.Commands -> {
            SetupChrome(stepNumber = step.number, stepCount = SetupStep.count, modifier = modifier) {
                SetupPracticeStep(
                    command = viewModel.practiceCommand,
                    downloadReady = viewModel.practiceDownloadReady,
                    downloadPercent = viewModel.practiceDownloadPercent,
                    playing = viewModel.practicePlaying,
                    positionSeconds = viewModel.practicePositionSeconds,
                    onPracticeLater = viewModel::practiceLater,
                    onFinish = viewModel::finishPractice,
                )
            }
        }

        // Step 5 is not built yet; until then the flow continues on the interim tail.
        SetupStep.Account -> {
            LaunchedEffect(step) { currentOnTail() }
        }
    }
}
