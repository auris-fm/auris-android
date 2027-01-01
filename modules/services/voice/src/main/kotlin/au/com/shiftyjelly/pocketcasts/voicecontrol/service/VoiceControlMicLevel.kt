package au.com.shiftyjelly.pocketcasts.voicecontrol.service

import au.com.shiftyjelly.pocketcasts.coroutines.di.ApplicationScope
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupCaptureStatus
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupMicLevel
import au.com.shiftyjelly.pocketcasts.voicecontrol.mic.MicLevelReader
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn

/**
 * The microphone's live input level for setup's wake-word wave.
 *
 * The capture pipeline is native: the energy gate computes each frame's RMS on the processing
 * thread (always, as one relaxed store), and this class polls that level through [MicLevelReader].
 * The level is cold: it polls only while step 3 is actually collecting it AND capture is running —
 * outside step 3 nothing runs, no JNI call, no ticker. The poll reads a level and drops it —
 * nothing is recorded, buffered or sent.
 *
 * Smoothing: fast attack, slow decay, so the wave breathes without flicker; the frame RMS jumps
 * frame to frame, the screen should not. While capture is not running the level is 0.
 */
@Singleton
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceControlMicLevel @Inject constructor(
    private val captureStatus: SetupCaptureStatus,
    private val reader: MicLevelReader,
    @ApplicationScope scope: CoroutineScope,
) : SetupMicLevel {

    override val level: StateFlow<Float> = captureStatus.capturing
        .flatMapLatest { capturing ->
            if (!capturing) {
                flowOf(0f)
            } else {
                flow {
                    var level = 0f
                    while (true) {
                        level = nextLevel(previous = level, rms = reader.read(), capturing = true)
                        emit(level)
                        delay(POLL_MS)
                    }
                }
            }
        }
        .stateIn(scope, SharingStarted.WhileSubscribed(stopTimeoutMillis = POLL_MS), 0f)

    companion object {
        /** The wave's update rate: 50 ms is smooth and cheap. */
        const val POLL_MS = 50L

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
    }
}
