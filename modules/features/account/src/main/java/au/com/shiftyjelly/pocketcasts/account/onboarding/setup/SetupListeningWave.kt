package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import au.com.shiftyjelly.pocketcasts.compose.theme
import kotlin.math.PI
import kotlin.math.sin

/** Test tag of the wave step 3 draws while it listens. */
const val SETUP_LISTENING_WAVE_TEST_TAG = "setup.wake.wave"

/** The wave's quiet-floor share of the swing: silent audio keeps a small visible wave. */
internal const val SETUP_WAVE_QUIET_FLOOR = 0.2f

/** The share of the swing a level drives: [SETUP_WAVE_QUIET_FLOOR] + level × the rest. */
internal fun setupWaveAmplitudeFraction(level: Float): Float = (SETUP_WAVE_QUIET_FLOOR + level.coerceIn(0f, 1f) * (1f - SETUP_WAVE_QUIET_FLOOR))

/**
 * The wave step 3 shows while it listens (onboarding.md: "The screen shows a wave while it
 * listens"): a moving sine line while the wake-word stage listens, breathing with the
 * microphone's real input level ([level], 0…1; a quiet floor keeps it visible when silent).
 * It is not drawn once the name is heard — the step takes it away. With Reduce Motion on the
 * wave stays still.
 */
@Composable
fun SetupListeningWave(
    modifier: Modifier = Modifier,
    reduceMotion: Boolean = false,
    color: Color? = null,
    level: Float = 0f,
) {
    val phase: Float = if (reduceMotion) {
        0f
    } else {
        val transition = rememberInfiniteTransition(label = "setup_wake_wave")
        val animated by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1400, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "setup_wake_wave_phase",
        )
        animated
    }
    val waveColor: Color = color ?: MaterialTheme.theme.colors.primaryText01

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(40.dp)
            .padding(top = 12.dp)
            .testTag(SETUP_LISTENING_WAVE_TEST_TAG),
    ) {
        val mid = size.height / 2f
        val amplitude = (size.height / 2f - 2f) * setupWaveAmplitudeFraction(level)
        val width = size.width.coerceAtLeast(1f)
        val path = Path()
        var x = 0f
        while (x <= width) {
            val angle = (x / width) * PI * 4 + phase * 2 * PI * 4
            val y = mid + amplitude * sin(angle).toFloat()
            if (x == 0f) path.moveTo(x, y) else path.lineTo(x, y)
            x += 2f
        }
        drawPath(path, waveColor, style = Stroke(width = 2.dp.toPx()))
    }
}
