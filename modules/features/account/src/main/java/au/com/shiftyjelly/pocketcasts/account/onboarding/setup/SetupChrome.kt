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
 * The setup design's values, read straight from setup.html's stylesheets (docs/design/
 * onboarding/setup.html in the core repo; the later stylesheet wins). The screens keep them in
 * both themes: the design is light-only, and a half-matched dark variant would match nothing.
 */
internal object SetupDesign {
    /** The gallery page colour in setup.html; the phone screens themselves sit on [screen]. */
    val galleryPage = Color(0xFFF3EDDE)

    /** Each article is one phone screen: this fills it edge to edge. */
    val screen = Color(0xFFFAF5EC)

    /** The screen's padding: top 32, sides 22, bottom 22. */
    val screenPaddingTop = 32.dp
    val screenPaddingX = 22.dp
    val screenPaddingBottom = 22.dp

    /** Brand: the mark at 32dp and "Auris" at 21sp bold. */
    val brand = Color(0xFF0B1324)
    val brandSymbolSize = 32.dp
    val brandTextSize = 21.sp
    val brandTracking = (-0.7).sp

    /** Headline h1: light, 34, line height 1.1, slightly tight. */
    val headlineColor = Color(0xFF22385C)
    val headlineSize = 34.sp
    val headlineLineHeight = 37.sp
    val headlineWeight = FontWeight.Light
    val headlineTracking = (-0.7).sp

    /** Body p: 16, line height 1.4, no extra tracking. */
    val bodyColor = Color(0xFF4A5B76)
    val bodySize = 16.sp
    val bodyLineHeight = 22.sp

    /** The step meter: a 5dp fill on the pale track, "Step N of 4" at 12sp beside it. */
    val barTrack = Color(0xFFC4D6E4)
    val barFill = Color(0xFF2A4E77)
    val barHeight = 5.dp
    val barLabelSize = 12.sp

    /** The dark demo panel: label at 13sp bold, big line at 23sp/600, both on panel blue. */
    val panel = Color(0xFF14263C)
    val panelRadius = 22.dp
    val panelLabel = Color(0xFFC4D6E4)
    val panelLabelSize = 13.sp
    val panelText = Color(0xFFFAF5EC)
    val panelTextSize = 23.sp
    val panelTextWeight = FontWeight.SemiBold
    val panelTextLineHeight = 32.sp

    /** The download progress inside the panel: pale fill on the screen's pale track. */
    val progressFill = Color(0xFFC4D6E4)
    val progressTrack = Color(0xFFFAF5EC)
    val progressHeight = 8.dp

    /** The numbered points of the microphone step. */
    val numCircle = Color(0xFFE3ECF3)
    val rowTitle = Color(0xFF22385C)

    /** The panel's inner spacing: label gap, bar gap and wave gap, per the design's margins. */
    val panelPadding = 16.dp
    val panelLabelGap = 36.dp
    val panelBarGap = 14.dp
    val panelWaveGap = 24.dp

    /** Lines outside the panel: the retry hint and the language offer. */
    val retryHintSize = 15.sp
    val offerLineSize = 14.sp

    /** The numbered rows: bold 16 on both sides, 14 to the text, 18 between rows. */
    val rowSize = 16.sp
    val rowTextGap = 14.dp
    val rowGap = 18.dp

    /** Title to body inside a row: the design's `.row p{margin:5px 0}`. */
    val rowBodyGap = 5.dp

    /** The opening's still lockup. */
    val openingNameSize = 34.sp
    val openingSloganSize = 17.sp

    /** The primary button: a rounded rectangle, not a pill, with a bold label. */
    val ctaRadius = 16.dp
    val ctaWeight = FontWeight.Bold
    val ctaSize = 16.sp

    /** The secondary action text under it. */
    val altColor = Color(0xFF2A4E77)
    val altWeight = FontWeight.SemiBold
    val altSize = 16.sp

    /** Step 4's aside (the example question) and its age notice. */
    val asideRadius = 20.dp
    val asideSize = 21.sp
    val asideLineHeight = 27.sp
    val termsSize = 13.sp
}

/**
 * The shared chrome of every setup screen: the design's screen background with the step meter
 * and the mark with "Auris" at the top. No Skip or Not now exists anywhere in setup.
 */
@Composable
fun SetupChrome(
    stepNumber: Int,
    stepCount: Int,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(SetupDesign.screen)
            .windowInsetsPadding(WindowInsets.statusBars)
            .padding(
                top = SetupDesign.screenPaddingTop,
                start = SetupDesign.screenPaddingX,
                end = SetupDesign.screenPaddingX,
                bottom = SetupDesign.screenPaddingBottom,
            ),
    ) {
        SetupProgressBar(
            stepNumber = stepNumber,
            stepCount = stepCount,
        )

        Spacer(Modifier.height(28.dp))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                painter = painterResource(AccountR.drawable.ic_auris_symbol_small),
                contentDescription = null,
                tint = SetupDesign.brand,
                modifier = Modifier.size(SetupDesign.brandSymbolSize),
            )
            Text(
                text = "Auris",
                fontSize = SetupDesign.brandTextSize,
                fontWeight = FontWeight.Bold,
                letterSpacing = SetupDesign.brandTracking,
                color = SetupDesign.brand,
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
                .height(SetupDesign.barHeight)
                .clip(RoundedCornerShape(50))
                .background(SetupDesign.barTrack),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(setupFillFraction(stepNumber = stepNumber, stepCount = stepCount).toFloat())
                    .height(SetupDesign.barHeight)
                    .clip(RoundedCornerShape(50))
                    .background(SetupDesign.barFill),
            )
        }

        Spacer(Modifier.width(12.dp))

        Text(
            text = stringResource(L10nR.string.onboarding_setup_step_of, stepNumber, stepCount),
            fontSize = SetupDesign.barLabelSize,
            color = SetupDesign.bodyColor,
            textAlign = TextAlign.Right,
        )
    }
}

/**
 * The fraction of the bar a step fills: the step over the step count (step 1 of 4 fills a
 * quarter).
 */
internal fun setupFillFraction(stepNumber: Int, stepCount: Int): Double = (stepNumber.toDouble() / stepCount).coerceIn(0.0, 1.0)
