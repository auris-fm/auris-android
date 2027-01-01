package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import android.Manifest
import android.animation.ValueAnimator
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import au.com.shiftyjelly.pocketcasts.account.onboarding.components.ContinueWithGoogleButton
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupStep
import au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingFlow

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

    // The design sets tracking only on h1, the brand and the aside; everything else is plain.
    val trackingFree = LocalTextStyle.current.copy(letterSpacing = 0.sp)

    CompositionLocalProvider(LocalTextStyle provides trackingFree) {
        if (viewModel.showingOpening) {
            SetupOpening(
                shouldPlayVideo = !reduceMotion,
                onEnd = viewModel::openingEnded,
                modifier = modifier,
            )
        } else {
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
                    val micLevel by viewModel.micLevel.collectAsState()
                    SetupChrome(stepNumber = step.number, stepCount = SetupStep.count, modifier = modifier) {
                        SetupWakeWordStep(
                            externalMicrophoneName = externalMicrophoneName,
                            didHearYou = viewModel.didHearYou,
                            retryHintShown = viewModel.retryHintShown,
                            showsListeningWave = viewModel.showsListeningWave,
                            downloadReady = viewModel.wakeWordDownloadReady,
                            downloadPercent = viewModel.wakeWordDownloadPercent,
                            micLevel = micLevel,
                            onContinue = viewModel::continueFromWakeWord,
                            reduceMotion = reduceMotion,
                        )
                    }
                }

                // Step 4 is the optional account: the design's "Sign in to ask" with Google,
                // email (the account module's code sign-in, shown in place) and guest. Guest
                // access opens the player; so does a completed sign-in, through the tail.
                SetupStep.Account -> {
                    var showingEmailSignIn by rememberSaveable { mutableStateOf(false) }
                    if (showingEmailSignIn) {
                        SetupEmailSignIn(
                            isSetup = true,
                            onSignedIn = { currentOnTail() },
                            onBack = { showingEmailSignIn = false },
                            modifier = modifier,
                        )
                    } else {
                        SetupChrome(stepNumber = step.number, stepCount = SetupStep.count, modifier = modifier) {
                            SetupAccountStep(
                                googleSignIn = {
                                    ContinueWithGoogleButton(
                                        flow = OnboardingFlow.InitialOnboarding,
                                        includePadding = false,
                                        filled = true,
                                        onComplete = { _, _ -> currentOnTail() },
                                    )
                                },
                                onContinueWithEmail = { showingEmailSignIn = true },
                                onContinueAsGuest = currentOnTail,
                            )
                        }
                    }
                }
            }
        }
    }
}
