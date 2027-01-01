package au.com.shiftyjelly.pocketcasts.voicecontrol.service

import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupCaptureStatus
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupMicLevel
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.OboeNative
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The microphone's live input level for setup's wake-word wave.
 *
 * The capture pipeline is native: the energy gate computes each frame's RMS on the processing
 * thread (always, as one relaxed store), and this holder polls that level at the wave's update
 * rate. The poll reads a level and drops it — nothing is recorded, buffered or sent.
 *
 * Smoothing: fast attack, slow decay, so the wave breathes without flicker; the frame RMS jumps
 * frame to frame, the screen should not. While capture is not running the level is 0.
 */
@Singleton
class VoiceControlMicLevel @Inject constructor(
    private val captureStatus: SetupCaptureStatus,
) : SetupMicLevel {
    private val mutableLevel = MutableStateFlow(0f)

    override val level: StateFlow<Float> = mutableLevel.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        scope.launch {
            while (isActive) {
                val capturing = captureStatus.capturing.value
                if (capturing) {
                    mutableLevel.value = nextLevel(
                        previous = mutableLevel.value,
                        rms = OboeNative.nativeGetInputLevel() / 1000.0,
                        capturing = true,
                    )
                    delay(POLL_MS)
                } else {
                    if (mutableLevel.value != 0f) mutableLevel.value = 0f
                    // Capture is off: no level to read, so idle slowly instead of spinning.
                    delay(IDLE_POLL_MS)
                }
            }
        }
    }

    companion object {
        /** The wave's update rate: 50 ms is smooth and cheap. */
        const val POLL_MS = 50L

        /** The idle tick while capture is off: no frames to read, so poll slowly. */
        const val IDLE_POLL_MS = 500L

        /**
         * The int16-domain RMS that maps to a full-scale level. The energy gate's speech bar sits
         * at 1500; about 2.7× that means loud speech reaches full swing without normal speech
         * pinning the wave.
         */
        const val FULL_SCALE_RMS = 4000.0

        /** Attack: half the remaining gap per 50 ms tick — the wave rises in ~2 ticks. */
        const val ATTACK = 0.5

        /** Decay: a tenth of the gap per tick — the wave falls over ~0.3–0.5 s. */
        const val DECAY = 0.1

        /**
         * The next smoothed level: normalise the frame RMS against full scale, then ease towards
         * it (fast up, slow down). Pure so a test can drive it without native code.
         */
        internal fun nextLevel(previous: Float, rms: Double, capturing: Boolean): Float {
            if (!capturing) return 0f
            val raw = (rms / FULL_SCALE_RMS).coerceIn(0.0, 1.0)
            val alpha = if (raw > previous) ATTACK else DECAY
            return (previous + (raw - previous) * alpha).toFloat().coerceIn(0f, 1f)
        }

        /** Frame RMS as the gate computes it, from samples — test helper mirroring the C++ loop. */
        internal fun rms(samples: ShortArray): Double {
            if (samples.isEmpty()) return 0.0
            var sum = 0.0
            for (s in samples) sum += s.toDouble() * s.toDouble()
            return sqrt(sum / samples.size.toDouble())
        }
    }
}
