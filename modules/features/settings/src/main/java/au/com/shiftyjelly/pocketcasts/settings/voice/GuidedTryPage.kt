package au.com.shiftyjelly.pocketcasts.settings.voice

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import au.com.shiftyjelly.pocketcasts.compose.buttons.RowTextButton
import au.com.shiftyjelly.pocketcasts.compose.components.TextH20
import au.com.shiftyjelly.pocketcasts.compose.components.TextP40
import au.com.shiftyjelly.pocketcasts.compose.theme
import au.com.shiftyjelly.pocketcasts.voicecontrol.download.GuidedTryStateMachine
import au.com.shiftyjelly.pocketcasts.localization.R as L10nR

/**
 * The guided first try's sheet over the player (spec onboarding.md, guided
 * first try): the three commands show at once and are done in order; a line
 * is ticked only when its recognized voice command ran and the player's real
 * state confirmed it. Dismissible at any point; offered once.
 */
@Composable
fun GuidedTryPage(
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: GuidedTryScreenViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val done = rememberUpdatedState(onDone)

    // Finished: all three commands confirmed — the sheet goes away by itself.
    LaunchedEffect(state.phase) {
        if (state.phase == GuidedTryStateMachine.Phase.Finished) done.value()
    }

    // The sheet sits at the bottom of the screen, over the player behind it.
    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .background(
                    MaterialTheme.theme.colors.primaryUi02,
                    RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
                )
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(24.dp))
            TextH20(
                text = stringResource(L10nR.string.onboarding_guided_try_title),
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(16.dp))
            TextP40(
                text = stringResource(L10nR.string.onboarding_guided_try_instruction),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(16.dp))
            for (command in GuidedTryStateMachine.ORDER) {
                CommandLine(
                    phraseRes = when (command) {
                        GuidedTryStateMachine.Command.Pause -> L10nR.string.onboarding_setup_say_pause
                        GuidedTryStateMachine.Command.Play -> L10nR.string.onboarding_setup_say_play
                        GuidedTryStateMachine.Command.SkipAhead -> L10nR.string.onboarding_setup_say_skip
                    },
                    ticked = command in state.ticked,
                )
            }
            Spacer(Modifier.height(8.dp))
            RowTextButton(
                text = stringResource(L10nR.string.not_now),
                onClick = {
                    viewModel.dismiss()
                    onDone()
                },
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** One sheet line: the phrase, and its tick once the command confirmed. */
@Composable
private fun CommandLine(phraseRes: Int, ticked: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(phraseRes),
            style = MaterialTheme.typography.body2,
            color = if (ticked) {
                MaterialTheme.theme.colors.primaryText02
            } else {
                MaterialTheme.theme.colors.primaryText01
            },
            modifier = Modifier.weight(1f),
        )
        Box(
            modifier = Modifier
                .size(24.dp)
                .background(
                    if (ticked) MaterialTheme.theme.colors.primaryInteractive01 else MaterialTheme.theme.colors.primaryUi05,
                    RoundedCornerShape(12.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (ticked) {
                Text(
                    text = "✓",
                    style = MaterialTheme.typography.caption,
                    color = MaterialTheme.theme.colors.primaryUi02,
                )
            }
        }
    }
}
