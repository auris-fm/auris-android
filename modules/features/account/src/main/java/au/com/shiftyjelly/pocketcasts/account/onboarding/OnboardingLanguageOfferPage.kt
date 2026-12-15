package au.com.shiftyjelly.pocketcasts.account.onboarding

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Surface
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import au.com.shiftyjelly.pocketcasts.compose.bars.SystemBarsStyles
import au.com.shiftyjelly.pocketcasts.compose.buttons.RowTextButton
import au.com.shiftyjelly.pocketcasts.compose.components.TextH10
import au.com.shiftyjelly.pocketcasts.compose.components.TextP40
import au.com.shiftyjelly.pocketcasts.compose.theme
import au.com.shiftyjelly.pocketcasts.preferences.voice.VoiceLanguageChooser
import au.com.shiftyjelly.pocketcasts.preferences.voice.VoiceLanguages
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.Locale
import javax.inject.Inject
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
        // Styled like the other onboarding screens: a TextH10 title, the
        // question in the normal text colour, and the languages as tappable
        // rows (review: "the offer screen still has the old styling").
        TextH10(
            text = stringResource(L10nR.string.onboarding_language_offer_title),
            modifier = Modifier.fillMaxWidth(),
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        TextP40(
            text = stringResource(L10nR.string.onboarding_language_offer_line),
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(24.dp))
        viewModel.languages.forEach { language ->
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.theme.colors.secondaryField01,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .clickable {
                        viewModel.choose(language)
                        onChosen()
                    },
            ) {
                Text(
                    viewModel.displayName(language),
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.theme.colors.primaryText01,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 14.dp),
                )
            }
        }

        Spacer(Modifier.weight(1f))

        // Text-style skip (like the mic step): choosing a language is the main
        // action here, so the filled button made skipping look primary.
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
        ) {
            RowTextButton(
                text = stringResource(L10nR.string.not_now),
                onClick = onSkipped,
            )
        }
        Spacer(Modifier.height(24.dp))
    }
}
