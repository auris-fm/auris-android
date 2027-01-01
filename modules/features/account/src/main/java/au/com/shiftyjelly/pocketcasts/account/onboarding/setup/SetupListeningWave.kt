package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import au.com.shiftyjelly.pocketcasts.compose.theme
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.delay

/** Test tag of the wave step 3 draws while it listens. */
const val SETUP_LISTENING_WAVE_TEST_TAG = "setup.wake.wave"

/** The wave's quiet-floor share of the swing: silent audio keeps a small visible wave. */
internal const val SETUP_WAVE_QUIET_FLOOR = 0.2f

/**
 * The share of the swing drawn: [SETUP_WAVE_QUIET_FLOOR] + level × the rest — or, under Reduce
 * Motion, the fixed [SETUP_WAVE_QUIET_FLOOR] whatever the level, so the wave is fully still (iOS
 * pauses the whole TimelineView there).
 */
internal fun setupWaveAmplitudeFraction(level: Float, reduceMotion: Boolean = false): Float = if (reduceMotion) {
    SETUP_WAVE_QUIET_FLOOR
} else {
    SETUP_WAVE_QUIET_FLOOR + level.coerceIn(0f, 1f) * (1f - SETUP_WAVE_QUIET_FLOOR)
}

/** Redraw interval: the phase steps every 50 ms (~20 fps) instead of every frame, because redrawing the sine path each frame is costly on software renderers. */
internal const val SETUP_WAVE_FRAME_MS = 50L

/** The phase advances this much per [SETUP_WAVE_FRAME_MS] tick: one full sweep in ~1.4 s. */
internal const val SETUP_WAVE_PHASE_STEP = 1f / 28f

/** The wave's phase: it steps every [SETUP_WAVE_FRAME_MS] while animating; it settles at 0 while Reduce Motion is on. */
@Composable
internal fun setupWavePhase(reduceMotion: Boolean): State<Float> {
    val phase = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(reduceMotion) {
        if (reduceMotion) {
            phase.floatValue = 0f
            return@LaunchedEffect
        }
        while (true) {
            phase.floatValue = (phase.floatValue + SETUP_WAVE_PHASE_STEP) % 1f
            delay(SETUP_WAVE_FRAME_MS)
        }
    }
    return phase
}

/**
 * The wave step 3 shows while it listens (onboarding.md: "The screen shows a wave while it
 * listens"): a moving sine line while the wake-word stage listens, breathing with the
 * microphone's real input level ([level], 0…1; a quiet floor keeps it visible when silent).
 * It is not drawn once the name is heard — the step takes it away. With Reduce Motion on the
 * wave stays still: its phase settles at 0 and its amplitude is fixed (the quiet floor), ignoring
 * the microphone level.
 */
@Composable
fun SetupListeningWave(
    modifier: Modifier = Modifier,
    reduceMotion: Boolean = false,
    color: Color? = null,
    level: Float = 0f,
) {
    val phase = setupWavePhase(reduceMotion)
    val waveColor: Color = color ?: MaterialTheme.theme.colors.primaryText01

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(40.dp)
            .padding(top = 12.dp)
            .testTag(SETUP_LISTENING_WAVE_TEST_TAG),
    ) {
        val mid = size.height / 2f
        val amplitude = (size.height / 2f - 2f) * setupWaveAmplitudeFraction(level, reduceMotion)
        val width = size.width.coerceAtLeast(1f)
        val path = Path()
        var x = 0f
        while (x <= width) {
            val angle = (x / width) * PI * 4 + phase.value * 2 * PI * 4
            val y = mid + amplitude * sin(angle).toFloat()
            if (x == 0f) path.moveTo(x, y) else path.lineTo(x, y)
            x += 2f
        }
        drawPath(path, waveColor, style = Stroke(width = 2.dp.toPx()))
    }
}
