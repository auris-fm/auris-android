package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import au.com.shiftyjelly.pocketcasts.account.R as AccountR
import au.com.shiftyjelly.pocketcasts.localization.R as L10nR

/**
 * The setup design's colours (docs/design/onboarding/setup.html in the core repo). The screens
 * keep them in both themes: the design is light-only, and a half-matched dark variant would
 * match nothing.
 */
internal object SetupDesign {
    val pageBackground = Color(0xFFF3EDDE)
    val cardBackground = Color(0xFFFAF5EC)
    val navy = Color(0xFF14263C)
    val body = Color(0xFF41546B)
    val barTrack = Color(0xFFC4D6E4)
    val panel = Color(0xFF1B2B44)
    val panelLabel = Color(0xFFC4D6E4)
}

/**
 * The shared chrome of every setup screen, matching the design: the "NN · WORD" eyebrow on the
 * page background, then the rounded card with the progress bar and the mark with "Auris". No
 * Skip or Not now exists anywhere in setup.
 */
@Composable
fun SetupChrome(
    stepNumber: Int,
    stepCount: Int,
    eyebrow: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(SetupDesign.pageBackground),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.statusBars)
                .padding(horizontal = 16.dp),
        ) {
            Spacer(Modifier.height(16.dp))

            Text(
                text = eyebrow.uppercase(),
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = SetupDesign.navy.copy(alpha = 0.55f),
                letterSpacing = 2.sp,
            )

            Spacer(Modifier.height(12.dp))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clip(RoundedCornerShape(28.dp))
                    .background(SetupDesign.cardBackground)
                    .padding(horizontal = 24.dp),
            ) {
                Spacer(Modifier.height(24.dp))

                SetupProgressBar(
                    stepNumber = stepNumber,
                    stepCount = stepCount,
                )

                Spacer(Modifier.height(32.dp))

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        painter = painterResource(AccountR.drawable.ic_auris_symbol_small),
                        contentDescription = null,
                        tint = SetupDesign.navy,
                        modifier = Modifier.size(width = 22.dp, height = 22.dp),
                    )
                    Text(
                        text = "Auris",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = SetupDesign.navy,
                    )
                }

                Spacer(Modifier.height(24.dp))

                Box(
                    contentAlignment = Alignment.TopStart,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                ) {
                    content()
                }
            }
        }
    }
}

/** The step progress bar: a single rounded fill on a pale track, with "Step N of M" beside it. */
@Composable
private fun SetupProgressBar(
    stepNumber: Int,
    stepCount: Int,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .weight(1f)
                .height(6.dp)
                .clip(RoundedCornerShape(50))
                .background(SetupDesign.barTrack),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(setupFillFraction(stepNumber = stepNumber, stepCount = stepCount).toFloat())
                    .height(6.dp)
                    .clip(RoundedCornerShape(50))
                    .background(SetupDesign.navy),
            )
        }

        Spacer(Modifier.width(12.dp))

        Text(
            text = stringResource(L10nR.string.onboarding_setup_step_of, stepNumber, stepCount),
            fontSize = 13.sp,
            color = SetupDesign.body,
            textAlign = TextAlign.Right,
        )
    }
}

/**
 * The fraction of the bar a step fills: the step over the step count (step 1 of 4 fills a
 * quarter).
 */
internal fun setupFillFraction(stepNumber: Int, stepCount: Int): Double =
    (stepNumber.toDouble() / stepCount).coerceIn(0.0, 1.0)
