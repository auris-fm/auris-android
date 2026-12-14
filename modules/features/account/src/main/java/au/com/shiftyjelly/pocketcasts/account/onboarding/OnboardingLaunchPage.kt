package au.com.shiftyjelly.pocketcasts.account.onboarding

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import au.com.shiftyjelly.pocketcasts.compose.bars.SystemBarsStyles
import au.com.shiftyjelly.pocketcasts.compose.images.HorizontalLogo
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay

/**
 * Step 1 of the intro flow: logo only. The model download starts here. The
 * screen advances on its own — no buttons; sign-in belongs only at step 6.
 */
@Composable
fun OnboardingLaunchPage(
    onNext: () -> Unit,
    onUpdateSystemBars: (SystemBarsStyles) -> Unit,
) {
    LaunchedEffect(Unit) {
        delay(TimeUnit.SECONDS.toMillis(LAUNCH_SECONDS))
        onNext()
    }
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            HorizontalLogo(
                modifier = Modifier.height(28.dp),
            )
            Spacer(Modifier.height(16.dp))
            Text("Auris")
        }
    }
}

private const val LAUNCH_SECONDS = 3L
