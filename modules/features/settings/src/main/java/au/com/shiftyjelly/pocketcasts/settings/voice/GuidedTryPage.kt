package au.com.shiftyjelly.pocketcasts.settings.voice

import android.Manifest
import android.content.pm.PackageManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.core.content.ContextCompat
import au.com.shiftyjelly.pocketcasts.compose.buttons.RowButton
import au.com.shiftyjelly.pocketcasts.compose.buttons.RowTextButton
import au.com.shiftyjelly.pocketcasts.compose.components.TextH10
import au.com.shiftyjelly.pocketcasts.compose.components.TextP40
import au.com.shiftyjelly.pocketcasts.voicecontrol.download.GuidedTryStateMachine
import au.com.shiftyjelly.pocketcasts.compose.theme
import au.com.shiftyjelly.pocketcasts.localization.R as L10nR

/**
 * The guided first try (spec onboarding.md): shows the phrase, waits until
 * earbuds or a headset are connected, listens, and confirms when the phrase's
 * pause runs. Dismissible; offered once. Styled like the intro steps.
 */
@Composable
fun GuidedTryPage(
    onDone: () -> Unit,
    viewModel: GuidedTryScreenViewModel = hiltViewModel(),
) {
    val phase by viewModel.phase.collectAsStateWithLifecycle()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp),
    ) {
        Spacer(Modifier.weight(1f))
        TextH10(
            text = stringResource(L10nR.string.onboarding_guided_try_title),
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .fillMaxWidth(),
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        TextP40(
            text = stringResource(L10nR.string.onboarding_guided_try_instruction),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(16.dp))
        Text(
            text = stringResource(
                when (phase) {
                    GuidedTryStateMachine.Phase.WaitingForHeadset -> L10nR.string.onboarding_guided_try_waiting
                    GuidedTryStateMachine.Phase.Listening -> L10nR.string.onboarding_guided_try_listening
                    GuidedTryStateMachine.Phase.Confirmed -> L10nR.string.onboarding_guided_try_confirmed
                    GuidedTryStateMachine.Phase.Dismissed -> L10nR.string.not_now
                },
            ),
            style = MaterialTheme.typography.body1,
            color = MaterialTheme.theme.colors.primaryText02,
            modifier = Modifier.fillMaxWidth(),
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.weight(1f))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
        ) {
            RowTextButton(
                text = stringResource(L10nR.string.not_now),
                onClick = {
                    viewModel.dismiss()
                    onDone()
                },
            )
        }
        Spacer(Modifier.height(24.dp))
    }
}

/**
 * Step 7's offer of the guided try: shown only while the models are
 * verified-ready, the microphone is granted, and the offer has not been spent
 * (spec onboarding.md: offered at step 7 when the models finish during the
 * intro; offered only once). Calls [onStartTry] to expand into the guided try.
 */
@Composable
fun GuidedTrySection(
    viewModel: GuidedTryScreenViewModel,
    onStartTry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val micGranted by produceState(initialValue = false) {
        value = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }
    val modelsReady by viewModel.modelsReady.collectAsStateWithLifecycle()
    val phase by viewModel.phase.collectAsStateWithLifecycle()

    val visible = micGranted && modelsReady && !viewModel.offeredBefore &&
        phase == GuidedTryStateMachine.Phase.WaitingForHeadset
    if (!visible) return

    RowButton(
        text = stringResource(L10nR.string.onboarding_guided_try_title),
        onClick = onStartTry,
        modifier = modifier.fillMaxWidth(),
    )
}
