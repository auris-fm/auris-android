package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import au.com.shiftyjelly.pocketcasts.compose.buttons.RowButton
import au.com.shiftyjelly.pocketcasts.compose.buttons.RowTextButton
import au.com.shiftyjelly.pocketcasts.compose.theme
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupPracticeCommand
import java.util.Locale
import au.com.shiftyjelly.pocketcasts.localization.R as L10nR

/**
 * Step 1 — headset. Checks for an external microphone on its own and shows the name once one
 * connects; without one, "Listen without voice" goes straight to the account step. On a phone
 * whose language has no voice support the step shows the language offer instead of the headset
 * check until a language is chosen.
 */
@Composable
fun SetupHeadsetStep(
    externalMicrophoneName: String?,
    offerShows: Boolean,
    offerLanguages: List<String>,
    onChooseLanguage: (String) -> Unit,
    onContinue: () -> Unit,
    onListenWithoutVoice: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (offerShows) {
        Column(
            modifier = modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.weight(1f))

            Text(
                text = stringResource(L10nR.string.onboarding_language_offer_line),
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.theme.colors.primaryText02,
                textAlign = TextAlign.Center,
            )

            Spacer(Modifier.height(16.dp))

            offerLanguages.chunked(2).forEach { rowLanguages ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                ) {
                    rowLanguages.forEach { language ->
                        Box(modifier = Modifier.weight(1f)) {
                            RowButton(
                                text = Locale.forLanguageTag(language).displayLanguage,
                                onClick = { onChooseLanguage(language) },
                                includePadding = false,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                    if (rowLanguages.size == 1) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }

            Spacer(Modifier.weight(1f))

            RowTextButton(
                text = stringResource(L10nR.string.onboarding_setup_listen_without_voice),
                onClick = onListenWithoutVoice,
            )
        }
        return
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        Spacer(Modifier.height(32.dp))

        Text(
            text = stringResource(L10nR.string.onboarding_setup_headset_title),
            fontSize = 28.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.theme.colors.primaryText01,
        )

        Spacer(Modifier.height(12.dp))

        Text(
            text = stringResource(L10nR.string.onboarding_setup_headset_body),
            fontSize = 17.sp,
            color = MaterialTheme.theme.colors.primaryText02,
        )

        Spacer(Modifier.weight(1f))

        if (externalMicrophoneName != null) {
            Text(
                text = if (externalMicrophoneName.isBlank()) {
                    stringResource(L10nR.string.onboarding_setup_headset_connected)
                } else {
                    stringResource(L10nR.string.onboarding_setup_headset_connected_named, externalMicrophoneName)
                },
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.theme.colors.primaryText01,
                modifier = Modifier.padding(bottom = 24.dp),
            )

            RowButton(
                text = stringResource(L10nR.string.onboarding_setup_continue),
                onClick = onContinue,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            Text(
                text = stringResource(L10nR.string.onboarding_setup_headset_waiting),
                fontSize = 15.sp,
                color = MaterialTheme.theme.colors.primaryText02,
            )

            Spacer(Modifier.height(12.dp))

            RowTextButton(
                text = stringResource(L10nR.string.onboarding_setup_listen_without_voice),
                onClick = onListenWithoutVoice,
            )
        }

        Spacer(Modifier.height(24.dp))
    }
}

/**
 * Step 2 — microphone. Says what the microphone is used for, then asks the system only on tap.
 */
@Composable
fun SetupMicrophoneStep(
    onAllowTap: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        Spacer(Modifier.height(32.dp))

        Text(
            text = stringResource(L10nR.string.onboarding_setup_microphone_title),
            fontSize = 28.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.theme.colors.primaryText01,
        )

        Spacer(Modifier.height(12.dp))

        Text(
            text = stringResource(L10nR.string.onboarding_setup_microphone_external),
            fontSize = 17.sp,
            color = MaterialTheme.theme.colors.primaryText01,
        )

        Spacer(Modifier.height(12.dp))

        Text(
            text = stringResource(L10nR.string.onboarding_setup_microphone_on_device),
            fontSize = 17.sp,
            color = MaterialTheme.theme.colors.primaryText01,
        )

        Spacer(Modifier.height(12.dp))

        Text(
            text = stringResource(L10nR.string.onboarding_setup_microphone_router),
            fontSize = 17.sp,
            color = MaterialTheme.theme.colors.primaryText01,
        )

        Spacer(Modifier.weight(1f))

        RowButton(
            text = stringResource(L10nR.string.onboarding_setup_allow_microphone),
            onClick = onAllowTap,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(Modifier.height(24.dp))
    }
}

/**
 * Step 3 — the wake word. Says "Auris" and watches for the wave while the microphone listens;
 * hearing the name moves the flow on to the practice step.
 */
@Composable
fun SetupWakeWordStep(
    externalMicrophoneName: String?,
    didHearYou: Boolean,
    retryHintShown: Boolean,
    showsListeningWave: Boolean,
    modifier: Modifier = Modifier,
    reduceMotion: Boolean = false,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        Spacer(Modifier.height(32.dp))

        Text(
            text = if (didHearYou) {
                stringResource(L10nR.string.onboarding_setup_heard_you)
            } else {
                stringResource(L10nR.string.onboarding_setup_wake_title)
            },
            fontSize = 28.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.theme.colors.primaryText01,
        )

        Spacer(Modifier.height(12.dp))

        Text(
            text = stringResource(L10nR.string.onboarding_setup_wake_body),
            fontSize = 17.sp,
            color = MaterialTheme.theme.colors.primaryText02,
        )

        if (showsListeningWave) {
            Spacer(Modifier.height(12.dp))
            SetupListeningWave(reduceMotion = reduceMotion)
        }

        Spacer(Modifier.height(24.dp))

        if (externalMicrophoneName != null) {
            Text(
                text = if (externalMicrophoneName.isBlank()) {
                    stringResource(L10nR.string.onboarding_setup_headset_connected)
                } else {
                    stringResource(L10nR.string.onboarding_setup_headset_connected_named, externalMicrophoneName)
                },
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.theme.colors.primaryText02,
            )
        }

        Spacer(Modifier.height(16.dp))

        Text(
            text = if (didHearYou) {
                stringResource(L10nR.string.onboarding_setup_heard_confirmation)
            } else {
                stringResource(L10nR.string.onboarding_setup_listening)
            },
            fontSize = 17.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.theme.colors.primaryText01,
        )

        if (retryHintShown) {
            Spacer(Modifier.height(12.dp))

            Text(
                text = stringResource(L10nR.string.onboarding_setup_wake_hint),
                fontSize = 15.sp,
                color = MaterialTheme.theme.colors.primaryText02,
            )
        }

        Spacer(Modifier.weight(1f))

        Spacer(Modifier.height(24.dp))
    }
}

/**
 * Step 4 — practice on the bundled clip. Says which command to try next, confirms it by the
 * clip's real state, and while the models download shows their progress with "Practice later".
 */
@Composable
fun SetupPracticeStep(
    command: SetupPracticeCommand?,
    downloadReady: Boolean,
    downloadPercent: Int?,
    playing: Boolean,
    positionSeconds: Double,
    onPracticeLater: () -> Unit,
    onFinish: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        Spacer(Modifier.height(32.dp))

        if (!downloadReady) {
            Text(
                text = stringResource(L10nR.string.onboarding_setup_heard_you),
                fontSize = 28.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.theme.colors.primaryText01,
            )

            Spacer(Modifier.height(12.dp))

            Text(
                text = stringResource(L10nR.string.onboarding_setup_heard_confirmation),
                fontSize = 17.sp,
                color = MaterialTheme.theme.colors.primaryText02,
            )

            Spacer(Modifier.height(24.dp))

            Text(
                text = stringResource(L10nR.string.onboarding_voice_getting_ready_progress, downloadPercent ?: 0),
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.theme.colors.primaryText01,
            )

            Spacer(Modifier.weight(1f))

            RowTextButton(
                text = stringResource(L10nR.string.onboarding_setup_practice_later),
                onClick = onPracticeLater,
            )
        } else {
            Text(
                text = stringResource(practiceTitle(command)),
                fontSize = 28.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.theme.colors.primaryText01,
            )

            Spacer(Modifier.height(12.dp))

            Text(
                text = stringResource(practiceHint(command)),
                fontSize = 17.sp,
                color = MaterialTheme.theme.colors.primaryText02,
            )

            Spacer(Modifier.height(24.dp))

            Text(
                text = stringResource(
                    if (playing) L10nR.string.onboarding_setup_playing else L10nR.string.onboarding_setup_paused,
                ) + " · " + SetupPracticeClock.format(positionSeconds),
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.theme.colors.primaryText02,
            )

            Spacer(Modifier.weight(1f))

            if (command == SetupPracticeCommand.Done) {
                RowButton(
                    text = stringResource(L10nR.string.onboarding_setup_finish_practice),
                    onClick = onFinish,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        Spacer(Modifier.height(24.dp))
    }
}

private fun practiceTitle(command: SetupPracticeCommand?): Int = when (command) {
    SetupPracticeCommand.Pause -> L10nR.string.onboarding_setup_say_pause
    SetupPracticeCommand.Play -> L10nR.string.onboarding_setup_say_play
    SetupPracticeCommand.SkipAhead -> L10nR.string.onboarding_setup_say_skip
    SetupPracticeCommand.Done -> L10nR.string.onboarding_setup_practice_done
    else -> L10nR.string.onboarding_setup_practice_title
}

private fun practiceHint(command: SetupPracticeCommand?): Int = when (command) {
    SetupPracticeCommand.Pause -> L10nR.string.onboarding_setup_pause_hint
    SetupPracticeCommand.Play -> L10nR.string.onboarding_setup_play_hint
    SetupPracticeCommand.SkipAhead -> L10nR.string.onboarding_setup_skip_hint
    SetupPracticeCommand.Done -> L10nR.string.onboarding_setup_practice_done_body
    else -> L10nR.string.onboarding_setup_practice_title
}
