package au.com.shiftyjelly.pocketcasts.account.onboarding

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
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import au.com.shiftyjelly.pocketcasts.compose.bars.SystemBarsStyles
import au.com.shiftyjelly.pocketcasts.compose.buttons.RowButton
import au.com.shiftyjelly.pocketcasts.compose.buttons.RowTextButton
import au.com.shiftyjelly.pocketcasts.preferences.voice.VoiceLanguageChooser
import au.com.shiftyjelly.pocketcasts.preferences.voice.VoiceLanguages
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import java.util.Locale
import au.com.shiftyjelly.pocketcasts.localization.R as L10nR

/**
 * Holds the intro offer's choice (a phone whose own language has no voice
 * support). The choice persists and starts that language's download once.
 */
@HiltViewModel
class OnboardingLanguageOfferViewModel @Inject constructor(
    private val chooser: VoiceLanguageChooser,
) : ViewModel() {
    fun choose(language: String) = chooser.choose(language)

    /** The offer's languages, in display order: the 8 voice-supported languages. */
    val languages: List<String> = VoiceLanguages.SUPPORTED_LANGUAGES.sorted()

    fun displayName(language: String): String =
        Locale.forLanguageTag(language).displayLanguage
}

/**
 * The intro's language offer, shown instead of step 3 on a phone whose
 * language has no voice support: the app says so in one line and offers to
 * use voice in one of the 8 supported languages. Choosing one shows step 3
 * and starts that language's download, once. Skipping continues without
 * voice — nothing downloads.
 */
@Composable
fun OnboardingLanguageOfferPage(
    onChosen: () -> Unit,
    onSkipped: () -> Unit,
    onUpdateSystemBars: (SystemBarsStyles) -> Unit,
    viewModel: OnboardingLanguageOfferViewModel = hiltViewModel(),
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp),
    ) {
        Spacer(Modifier.height(48.dp))
        Text(stringResource(L10nR.string.onboarding_language_offer_line), textAlign = TextAlign.Center)
        Spacer(Modifier.height(24.dp))
        viewModel.languages.forEach { language ->
            RowTextButton(
                text = viewModel.displayName(language),
                onClick = {
                    viewModel.choose(language)
                    onChosen()
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Spacer(Modifier.weight(1f))

        Row(modifier = Modifier.fillMaxWidth()) {
            RowButton(
                text = stringResource(L10nR.string.onboarding_not_now),
                onClick = onSkipped,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Spacer(Modifier.height(24.dp))
    }
}
