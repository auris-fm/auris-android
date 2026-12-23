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

/**
 * First-run setup: the opening (once per install), then steps 1–5 under the shared chrome.
 * Steps 3–5 are not built yet; from the wake word on, the flow hands off to the interim tail
 * (recommendations → sign in → into the app).
 */
@Composable
fun SetupRoot(
    onTail: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: SetupViewModel = hiltViewModel(),
) {
    val currentOnTail by rememberUpdatedState(onTail)

    if (viewModel.showingOpening) {
        val reduceMotion = !ValueAnimator.areAnimatorsEnabled()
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

        // Steps 3–4 arrive in the next increment; until then the flow continues on the interim tail.
        SetupStep.WakeWord,
        SetupStep.Commands,
        SetupStep.Account,
        -> {
            LaunchedEffect(step) { currentOnTail() }
        }
    }
}
