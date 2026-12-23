package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import au.com.shiftyjelly.pocketcasts.compose.theme
import au.com.shiftyjelly.pocketcasts.account.R as AccountR
import au.com.shiftyjelly.pocketcasts.localization.R as L10nR

/**
 * The shared chrome of every setup screen: the mark with "Auris" and the five-step progress bar
 * ("Step N of 5"). No Skip or Not now exists anywhere in setup.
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
            .windowInsetsPadding(WindowInsets.statusBars)
            .padding(horizontal = 16.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(top = 16.dp),
        ) {
            Icon(
                painter = painterResource(AccountR.drawable.ic_auris_symbol_small),
                contentDescription = null,
                tint = MaterialTheme.theme.colors.primaryText01,
                modifier = Modifier.size(width = 24.dp, height = 24.dp),
            )
            Text(
                text = "Auris",
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.theme.colors.primaryText01,
            )
        }

        SetupProgressBar(
            stepNumber = stepNumber,
            stepCount = stepCount,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp),
        )

        Text(
            text = stringResource(L10nR.string.onboarding_setup_step_of, stepNumber, stepCount),
            fontSize = 13.sp,
            color = MaterialTheme.theme.colors.primaryText02,
            modifier = Modifier.padding(top = 6.dp),
        )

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

/** The step progress bar: segments, not a smooth fill, so "Step N of 5" reads at a glance. */
@Composable
private fun SetupProgressBar(
    stepNumber: Int,
    stepCount: Int,
    modifier: Modifier = Modifier,
) {
    val filled = setupFilledSegments(fraction = stepNumber.toDouble() / stepCount, stepCount = stepCount)
    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = modifier.height(4.dp),
    ) {
        for (segment in 1..stepCount) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(4.dp)
                    .clip(RoundedCornerShape(50))
                    .background(
                        if (segment <= filled) {
                            MaterialTheme.theme.colors.primaryText01
                        } else {
                            MaterialTheme.theme.colors.primaryText02.copy(alpha = 0.3f)
                        },
                    ),
            )
        }
    }
}

/**
 * The segments shown for a progress fraction: the steps that fraction stands for (step 1 of 5 is
 * 0.2 — the first segment). The epsilon keeps a fraction that rounds just under its step from
 * losing a segment.
 */
internal fun setupFilledSegments(fraction: Double, stepCount: Int): Int = (fraction * stepCount + 0.001).toInt().coerceIn(0, stepCount)
