package au.com.shiftyjelly.pocketcasts.account.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import au.com.shiftyjelly.pocketcasts.localization.R as L10nR
import au.com.shiftyjelly.pocketcasts.compose.bars.SystemBarsStyles
import au.com.shiftyjelly.pocketcasts.compose.buttons.RowButton
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay

/**
 * Step 2 of the intro flow: one screen with a conversation card — a spoken
 * request, Auris's reply and a player row — for three things Auris does,
 * under the tabs Ask, Jump and Find. The card moves to the next item on its
 * own every few seconds and loops; tapping a tab shows that item and stops
 * the cycling. Replaces the inherited quotes carousel.
 */
@Composable
fun OnboardingWhatIsAurisPage(
    onNext: () -> Unit,
    onUpdateSystemBars: (SystemBarsStyles) -> Unit,
) {
    val items = introCardItems()
    val cycler = remember { IntroCardCycler(items) }
    var currentIndex by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        while (true) {
            delay(TimeUnit.SECONDS.toMillis(CYCLE_SECONDS))
            cycler.tick()
            currentIndex = cycler.currentIndex
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp),
    ) {
        Spacer(Modifier.height(48.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            items.forEachIndexed { index, item ->
                RowButton(
                    text = stringResource(item.tabLabelRes),
                    includePadding = false,
                    modifier = Modifier.weight(1f, fill = false),
                    onClick = {
                        cycler.select(index)
                        currentIndex = index
                    },
                )
            }
        }

        Spacer(Modifier.height(32.dp))
        val item = items[currentIndex]
        Text(stringResource(item.requestRes), textAlign = TextAlign.Center)
        Spacer(Modifier.height(16.dp))
        Text(stringResource(item.replyRes), textAlign = TextAlign.Center)

        Spacer(Modifier.weight(1f))

        RowButton(
            text = stringResource(L10nR.string.onboarding_next),
            onClick = onNext,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(24.dp))
    }
}

private const val CYCLE_SECONDS = 4L

/** One thing Auris does, as a spoken request and Auris's reply. */
private data class IntroCardItem(
    val tabLabelRes: Int,
    val requestRes: Int,
    val replyRes: Int,
)

/** The three spec items: Ask, Jump and Find. */
private fun introCardItems() = listOf(
    IntroCardItem(
        tabLabelRes = L10nR.string.onboarding_what_is_tab_ask,
        requestRes = L10nR.string.onboarding_what_is_ask_request,
        replyRes = L10nR.string.onboarding_what_is_ask_reply,
    ),
    IntroCardItem(
        tabLabelRes = L10nR.string.onboarding_what_is_tab_jump,
        requestRes = L10nR.string.onboarding_what_is_jump_request,
        replyRes = L10nR.string.onboarding_what_is_jump_reply,
    ),
    IntroCardItem(
        tabLabelRes = L10nR.string.onboarding_what_is_tab_find,
        requestRes = L10nR.string.onboarding_what_is_find_request,
        replyRes = L10nR.string.onboarding_what_is_find_reply,
    ),
)
