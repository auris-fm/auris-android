package au.com.shiftyjelly.pocketcasts.account.onboarding

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import au.com.shiftyjelly.pocketcasts.compose.bars.SystemBarsStyles
import au.com.shiftyjelly.pocketcasts.compose.images.HorizontalLogo
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Step 1 of the intro flow: logo only. The model download starts here. The
 * screen advances on its own — no buttons; sign-in belongs only at step 6.
 */
@Composable
fun OnboardingLaunchPage(
    onNext: () -> Unit,
    onUpdateSystemBars: (SystemBarsStyles) -> Unit,
    /** Suspends until the model download's schedule attempt has finished. */
    awaitScheduleAttempted: suspend () -> Unit,
) {
    LaunchedEffect(Unit) {
        // Step 1 ends once the first frame is drawn AND the download has been
        // scheduled — a launch screen, not something the user waits on. The
        // timeout only guards a schedule the platform refused (the next
        // foreground retries); the user never waits longer than that.
        withTimeoutOrNull(TimeUnit.SECONDS.toMillis(LAUNCH_TIMEOUT_SECONDS)) {
            withFrameNanos { }
            awaitScheduleAttempted()
        }
        onNext()
    }
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            // Auris wordmark text: the repo has no Auris logo asset yet (the
            // shared HorizontalLogo is the Pocket Casts mark). Swap in the asset
            // when design supplies it.
            Text(
                text = "Auris",
                fontSize = 22.sp,
                fontWeight = FontWeight.W700,
            )
        }
    }
}

private const val LAUNCH_TIMEOUT_SECONDS = 10L
