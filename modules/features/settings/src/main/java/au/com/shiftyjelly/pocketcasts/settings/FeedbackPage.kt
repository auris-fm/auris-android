package au.com.shiftyjelly.pocketcasts.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.AppBarDefaults
import androidx.compose.material.MaterialTheme
import androidx.compose.material.OutlinedTextField
import androidx.compose.material.Text
import androidx.compose.material.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import au.com.shiftyjelly.pocketcasts.compose.bars.NavigationButton
import au.com.shiftyjelly.pocketcasts.compose.bars.ThemedTopAppBar
import au.com.shiftyjelly.pocketcasts.compose.buttons.RowButton
import au.com.shiftyjelly.pocketcasts.compose.components.TextP40
import au.com.shiftyjelly.pocketcasts.compose.theme
import au.com.shiftyjelly.pocketcasts.settings.viewmodel.FeedbackViewModel
import au.com.shiftyjelly.pocketcasts.localization.R as LR

/**
 * Settings → Help & feedback: the app's own feedback form (feedback-and-error-triage.md, What
 * the apps send). One message field and a Send button; asks for no name or email. Nothing is
 * sent until Send is tapped, and leaving the form sends nothing.
 *
 * Send is disabled until the message has text. Once the SDK accepts the report, [onAccept] is
 * called so the host shows the confirmation and closes the form; a refusal keeps the message
 * and shows the failure line.
 */
@Composable
fun FeedbackPage(
    state: FeedbackViewModel.State,
    onMessageChange: (String) -> Unit,
    onSend: () -> Unit,
    onGoBack: () -> Unit,
    onAccept: () -> Unit,
    modifier: Modifier = Modifier,
    bottomInset: Dp = 0.dp,
    appBarInsets: WindowInsets = AppBarDefaults.topAppBarWindowInsets,
) {
    val currentOnAccept by rememberUpdatedState(onAccept)
    LaunchedEffect(state.sent) {
        if (state.sent) {
            currentOnAccept()
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(bottom = bottomInset),
    ) {
        ThemedTopAppBar(
            title = stringResource(LR.string.feedback_form_title),
            navigationButton = NavigationButton.Back,
            onNavigationClick = onGoBack,
            windowInsets = appBarInsets,
        )
        Column(
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(MaterialTheme.theme.colors.primaryUi01)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
        ) {
            MessageField(
                message = state.message,
                editable = state.isEditable,
                onMessageChange = onMessageChange,
            )
            if (state.failed) {
                TextP40(
                    text = stringResource(LR.string.feedback_form_send_failed),
                    color = MaterialTheme.theme.colors.support05,
                )
            }
            if (state.unavailable) {
                // English only on purpose: this note shows in local builds without a Sentry DSN,
                // which never ship, so it is not worth a translation round (spec decision).
                TextP40(
                    text = "Feedback isn't available in this build.",
                    color = MaterialTheme.theme.colors.primaryText02,
                )
            }
            RowButton(
                text = stringResource(LR.string.feedback_form_send),
                enabled = state.canSend,
                onClick = onSend,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun MessageField(
    message: String,
    editable: Boolean,
    onMessageChange: (String) -> Unit,
) {
    val colors = MaterialTheme.theme.colors
    OutlinedTextField(
        value = message,
        onValueChange = onMessageChange,
        placeholder = { Text(stringResource(LR.string.feedback_form_message_placeholder)) },
        enabled = editable,
        shape = RoundedCornerShape(8.dp),
        colors = TextFieldDefaults.outlinedTextFieldColors(
            textColor = colors.primaryText01,
            placeholderColor = colors.primaryText02,
            focusedBorderColor = colors.primaryInteractive01,
            unfocusedBorderColor = colors.primaryField03,
            cursorColor = colors.primaryInteractive01,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 180.dp),
    )
}
