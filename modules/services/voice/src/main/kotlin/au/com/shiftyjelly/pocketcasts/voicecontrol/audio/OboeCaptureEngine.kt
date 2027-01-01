package au.com.shiftyjelly.pocketcasts.voicecontrol.audio

import android.content.res.AssetManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import timber.log.Timber

/**
 * Namespacing object for JNI native function declarations.
 *
 * Loads the pocketcasts_voice_capture native library at class initialization time.
 */
internal object OboeNative {
    init {
        System.loadLibrary("pocketcasts_voice_capture")
        Timber.i("Oboe native library loaded")
    }

    // Atomic capture + VAD start (single mutex scope — prevents race with close).
    // Passes AssetManager so the Silero VAD ONNX session can be initialized.
    external fun nativeStartCaptureAndVad(sampleRate: Int, channels: Int, assetManager: AssetManager): Boolean

    // Atomic capture + VAD stop
    external fun nativeStopCaptureAndVad()

    // Acquisition: open the input stream without starting it, so the device it selected can
    // be confirmed before any audio flows. Returns the AAudio device id (kUnspecified = 0),
    // or -1 when the stream could not be opened.
    external fun nativeOpenInputCapture(sampleRate: Int, channels: Int): Int

    // Start a stream opened by nativeOpenInputCapture. No-op (true) when already active.
    external fun nativeStartInputStream(): Boolean

    // Close any stream opened by nativeOpenInputCapture. Idempotent.
    external fun nativeCloseInputCapture()

    external fun nativeIsCapturing(): Boolean

    /**
     * The device the live capture stream is routed to, or [NO_ROUTED_DEVICE] when none is observed.
     *
     * Read from the opened stream, which is the only source of the ACTUAL capture device. Enumeration
     * reports what is available, not what capture uses, so an enumerated device must never stand in
     * for this value when it is unknown.
     */
    external fun nativeRoutedCaptureDeviceId(): Int

    /** No capture device is observed: the platform does not report one for the live stream. */
    const val NO_ROUTED_DEVICE = 0

    /**
     * The live stream's frame/time observation, as
     * `[framePosition, timestampNs, sampleRate, observable]`.
     *
     * `framePosition` and `timestampNs` describe ONE instant on the platform's monotonic clock, and
     * `sampleRate` converts between them, so a sample at stream position `p` is at
     * `timestampNs + (p - framePosition) * 1e9 / sampleRate`. `observable == 0` means the platform
     * reports no timestamp for this stream; callers must treat the alignment as unknown rather than
     * substituting the frame counter for a time.
     *
     * Read on the polling thread, never from the audio callback -- the platform documents that calling
     * the timestamp API there is unreliable before Android R.
     */
    external fun nativeCaptureClock(): LongArray

    /** See [NativeVadProcessor.getInInProgressOrigin]; zeros when absent. */
    external fun nativeGetInProgressOrigin(generation: Long, out: LongArray)

    /** See [NativeVadProcessor.getInInProgressRange]; 0 when inactive, stale or out of range. */
    external fun nativeGetInProgressRange(generation: Long, fromSample: Int, out: ShortArray): Int

    /**
     * Whether libonnxruntime.so is already loaded in this process. Lets a test assert that capture
     * succeeds without wake/embedding/transcriber setup having run first.
     */
    external fun nativeIsOrtLoaded(): Boolean

    /** Frames the VAD has consumed from capture since start, for reachability diagnostics. */
    external fun nativeGetFramesConsumed(): Long

    /** The energy gate's input RMS for the most recent frame, scaled by 1000 (int16 domain). */
    external fun nativeGetInputLevel(): Long

    /**
     * Aggregate detector diagnosis, or null when diagnostics are off. Order matches the native
     * contract: rms x1000, score x1000, speechFrames, silentFrames, then gatePassed,
     * isSpeech and speechActive as 0/1. Aggregates only; no audio crosses this boundary.
     */
    external fun nativeGetVadDiagnostics(): LongArray
    external fun nativeSetVadDiagnosticsEnabled(enabled: Boolean)
    external fun nativeWaitForVadEvent(timeoutMs: Int, generationOut: LongArray, raisedAtMsOut: LongArray): Int
    external fun nativeGetSpeechPcm(buffer: ShortArray): Int

    /** Ranged copy-out: fills [out] from native speech at offset [fromSample]; returns written. */
    external fun nativeGetSpeechPcmRange(out: ShortArray, fromSample: Int): Int
    external fun nativeGetSpeechPcmSize(): Int

    /**
     * ONE call returns the coherent in-progress snapshot: PCM copied into [buffer], and
     * [header] = [generation, onsetSample, sizeSamples]. Returns how many samples were copied;
     * 0 when no utterance is in progress.
     */
    external fun nativeGetInProgressSnapshot(buffer: ShortArray, header: LongArray): Int

    /** The in-progress utterance length at which the cutoff event (4) fires once, in samples. 0 disables. */
    external fun nativeSetEarlyWakeCutoff(samples: Int)
    external fun nativeGetSpeechOnsetSample(): Int
    external fun nativeGetSpeechEndSample(): Int

    /**
     * The absolute consumed-stream sample position of the LAST completed segment's end, recorded by
     * the VAD when it finalized the segment -- not read afterwards. Positions count samples consumed
     * from capture since start, the same space the ring buffer's write cursor and the stream's frame
     * position live in (mono). Valid only immediately after a speech-ended event, alongside the
     * other segment getters.
     */
    external fun nativeGetSpeechEndStreamPosition(): Long
}

/**
 * The native capture operations, behind an interface so capture ownership (which stream a
 * teardown belongs to) can be unit tested without Oboe/JNI.
 */
interface CaptureHardware {
    fun startCaptureAndVad(sampleRate: Int, channels: Int, assetManager: AssetManager): Boolean

    fun stopCaptureAndVad()

    fun openInputCapture(sampleRate: Int, channels: Int): Int

    fun startInputStream(): Boolean

    fun closeInputCapture()

    fun isCapturing(): Boolean

    fun waitForVadEvent(timeoutMs: Int, generationOut: LongArray, raisedAtMsOut: LongArray): Int

    fun getSpeechPcm(buffer: ShortArray): Int

    /**
     * Copies speech samples starting at native offset [fromSample] into [out] (exact reserved
     * size). Returns the number of samples written; allocates NOTHING on the native side beyond
     * the direct GetShortArrayElements copy into [out].
     */
    fun getSpeechPcmRange(out: ShortArray, fromSample: Int): Int

    fun getSpeechPcmSize(): Int

    fun getSpeechOnsetSample(): Int

    /** See [OboeNative.nativeGetInProgressSnapshot]: one locked call for generation, onset, size and PCM. */
    fun getInProgressSnapshot(buffer: ShortArray, header: LongArray): Int

    /** See [OboeNative.nativeSetEarlyWakeCutoff]. */
    fun setEarlyWakeCutoff(samples: Int)

    fun getSpeechEndSample(): Int

    /** See [OboeNative.nativeGetSpeechEndStreamPosition]. */
    fun getSpeechEndStreamPosition(): Long

    /** See [OboeNative.nativeGetFramesConsumed]. */
    fun getFramesConsumed(): Long

    /**
     * The latest capture-clock observation (`getTimestamp`): `[framePosition, timestampNs,
     * sampleRate, observable]`, or null when the stream reports none. Read on demand so any
     * consumer can place a stream position on the monotonic clock.
     */
    fun getCaptureClock(): LongArray? = null

    /**
     * The ABSOLUTE stream frame of the ACTIVE utterance's retained-buffer sample 0 (pre-roll
     * included) for [utteranceGeneration], as `[generation, originFrame]`, or null when inactive,
     * stale, or the capture accounting is not continuous. Null stays null: an absent origin must
     * never become stream start.
     */
    fun getInProgressOrigin(utteranceGeneration: Long): LongArray? = null

    /**
     * A cursor read of the ACTIVE utterance's retained PCM from [fromSample] into [out], valid
     * only for [utteranceGeneration]. Returns the number of samples copied; 0 when inactive,
     * stale, or out of range. The caller decides what it has processed, so no fixed prefix can
     * freeze under a long utterance.
     */
    fun getInProgressRange(utteranceGeneration: Long, fromSample: Int, out: ShortArray): Int = 0
}

/** The production [CaptureHardware], delegating to the JNI bridge. */
class OboeCaptureHardware : CaptureHardware {
    override fun startCaptureAndVad(sampleRate: Int, channels: Int, assetManager: AssetManager): Boolean = OboeNative.nativeStartCaptureAndVad(sampleRate, channels, assetManager)

    override fun stopCaptureAndVad() = OboeNative.nativeStopCaptureAndVad()
    override fun openInputCapture(sampleRate: Int, channels: Int): Int = OboeNative.nativeOpenInputCapture(sampleRate, channels)
    override fun startInputStream(): Boolean = OboeNative.nativeStartInputStream()
    override fun closeInputCapture() = OboeNative.nativeCloseInputCapture()
    override fun isCapturing(): Boolean = OboeNative.nativeIsCapturing()
    override fun waitForVadEvent(timeoutMs: Int, generationOut: LongArray, raisedAtMsOut: LongArray): Int = OboeNative.nativeWaitForVadEvent(timeoutMs, generationOut, raisedAtMsOut)
    override fun getSpeechPcm(buffer: ShortArray): Int = OboeNative.nativeGetSpeechPcm(buffer)
    override fun getSpeechPcmRange(out: ShortArray, fromSample: Int): Int = OboeNative.nativeGetSpeechPcmRange(out, fromSample)
    override fun getSpeechPcmSize(): Int = OboeNative.nativeGetSpeechPcmSize()
    override fun getSpeechOnsetSample(): Int = OboeNative.nativeGetSpeechOnsetSample()
    override fun getInProgressSnapshot(buffer: ShortArray, header: LongArray): Int = OboeNative.nativeGetInProgressSnapshot(buffer, header)
    override fun setEarlyWakeCutoff(samples: Int) = OboeNative.nativeSetEarlyWakeCutoff(samples)
    override fun getSpeechEndSample(): Int = OboeNative.nativeGetSpeechEndSample()
    override fun getSpeechEndStreamPosition(): Long = OboeNative.nativeGetSpeechEndStreamPosition()
    override fun getFramesConsumed(): Long = OboeNative.nativeGetFramesConsumed()
    override fun getCaptureClock(): LongArray? = OboeNative.nativeCaptureClock()
    override fun getInProgressRange(utteranceGeneration: Long, fromSample: Int, out: ShortArray): Int = OboeNative.nativeGetInProgressRange(utteranceGeneration, fromSample, out)
    override fun getInProgressOrigin(utteranceGeneration: Long): LongArray? {
        val out = LongArray(2)
        OboeNative.nativeGetInProgressOrigin(utteranceGeneration, out)
        return out.takeIf { it[1] > 0L }
    }
}

/** Configuration constants shared between Kotlin capture loop and native code. */
internal object OboeConfig {
    const val SAMPLE_RATE_HZ = 16_000
    const val CHANNELS = 1
    const val FRAMES_PER_POLL = 1024 // 64ms at 16kHz

    /**
     * How often the liveness check reads the consumed-frame counter while no event arrives. This is
     * also the window each read covers, so the accumulated stall is a whole number of these windows.
     */
    const val LIVENESS_POLL_MS = 500L

    /**
     * How long capture may run without the native VAD consuming a single frame before the stream is
     * treated as dead: five polling windows, so the check fires on the fifth consecutive read that
     * saw no progress. The VAD consumes audio in [FRAMES_PER_POLL]-frame chunks (one 64 ms chunk at
     * 16 kHz), so a single polling window holds about eight of them, not one; the liveness read
     * samples the consumed-frame counter once per window whatever the chunk cadence. A stream that
     * delivers nothing for this long is not merely quiet, it is not delivering at all — silence
     * still reaches the VAD, only a dead or disconnected stream does not.
     */
    const val STARVED_AFTER_MS = LIVENESS_POLL_MS * 5
}

/**
 * Capture engine using Oboe native library via JNI.
 *
 * The Oboe audio callback writes samples into a native lock-free ring buffer.
 * A C++ VAD processing thread consumes that buffer, runs Silero VAD inference,
 * and signals speech events. A Kotlin coroutine blocks on these events and
 * emits [VoiceSegmenterResult] to downstream consumers.
 *
 * All JNI calls are made from the single collector coroutine context.
 *
 * Native capture is owned by [MicrophoneCapture] and keyed to the [generation] of the stream
 * this engine attached to. The engine never stops native capture itself: it reports its
 * teardown through [onFinished], which stops the stream only while this generation still owns
 * it. That scoping is what makes a stale collector's `finally` unable to stop a capture opened
 * for a replacement session.
 */
// The native capture reported a fault rather than an ordinary end.
//
// Distinct from a normal completion on purpose: the detector discards its frames when it faults, so a
// turn that treats this as a clean end would drop the user's session with no error, no result and no
// recovery once the noise stops. Thrown so the collector owns restarting.
internal class VoiceCaptureFaultException(message: String) : Exception(message)

internal class OboeCaptureEngine(
    private val hardware: CaptureHardware,
    private val assetManager: AssetManager,
    val generation: Long,
    private val onFinished: (OboeCaptureEngine) -> Unit,
) {

    @Volatile
    private var disposed = false

    /**
     * Attaches the native VAD pipeline to the stream the confirmation path already opened and
     * started. It does not open or start a stream: the opened stream is the authority on which
     * microphone is selected, so capture must never begin here. Returns false when no confirmed
     * stream is active or the VAD pipeline could not start.
     */
    fun attachCapture(): Boolean {
        // Configure the native cutoff so the VAD publishes the early-wake event at the same length
        // the wake scorer would need: one constant, one side of the boundary.
        hardware.setEarlyWakeCutoff(au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.EarlyWakeScore.CUTOFF_SAMPLES)
        return hardware.startCaptureAndVad(OboeConfig.SAMPLE_RATE_HZ, OboeConfig.CHANNELS, assetManager)
    }

    /**
     * Consumes VAD events from an attached capture; [attachCapture] must have returned true
     * first. The stream is torn down in the flow's `finally`, so stopping this collection always
     * stops native capture.
     */
    fun captureEvents(): Flow<VoiceSegmenterResult> = flow {
        try {
            // Liveness: a stream can stay "running" while delivering nothing at all — an AirPods mic
            // route that closed, an AAudio disconnect the platform did not report. Silence still
            // reaches the VAD (it consumes a frame every 64 ms whatever the input), so a consumed
            // count that does not move while events keep timing out means the stream is starved, not
            // quiet. Its end is surfaced as the same termination a stopped stream produces, so the
            // service's existing restart path is what reacts; nothing new is started here.
            var framesAtLastLivenessCheck = hardware.getFramesConsumed()
            var msSinceFramesMoved = 0L
            while (currentCoroutineContext().isActive && !disposed) {
                // Every event carries the generation of the utterance it belongs to, read by the
                // native pop under the same lock that installed its payload.
                val generationOut = LongArray(1)
                val raisedAtMsOut = LongArray(1)
                when (val event = hardware.waitForVadEvent(OboeConfig.LIVENESS_POLL_MS.toInt(), generationOut, raisedAtMsOut)) {
                    1 -> emit(VoiceSegmenterResult.SpeechStarted(startedAtMs = raisedAtMsOut[0]))

                    // The early-wake cutoff: the in-progress utterance passed the wake window's
                    // length, so the engine can score the wake word while the user is still speaking.
                    // The generation travels with the event: a cutoff for a finished utterance is
                    // dropped by the engine, not scored against the utterance now in progress.
                    4 -> emit(VoiceSegmenterResult.SpeechContinuing(utteranceGeneration = generationOut[0]))

                    // The first silent frame after speech: where an early connection opens, outside
                    // the grace window.
                    3 -> emit(VoiceSegmenterResult.TrailingSilenceBegan)

                    2 -> {
                        val totalSamples = hardware.getSpeechPcmSize()
                        if (totalSamples > 0) {
                            val buffer = ShortArray(totalSamples)
                            val copied = hardware.getSpeechPcm(buffer)
                            if (copied > 0) {
                                val speechOnsetSample = hardware.getSpeechOnsetSample()
                                // 0 means the segmenter does not report it, which the engine reads as
                                // unknown — so unlike onset, 0 is a legal value here and must not throw.
                                val speechEndSample = hardware.getSpeechEndSample()
                                require(speechEndSample in 0..copied) {
                                    "Native VAD speech end $speechEndSample outside 0..$copied"
                                }
                                require(speechOnsetSample in 0 until copied) {
                                    "Native VAD speech onset $speechOnsetSample outside 0 until $copied"
                                }
                                val frames = mutableListOf<PcmAudioFrame>()
                                var offset = 0
                                while (offset < copied) {
                                    val frameSize = minOf(OboeConfig.FRAMES_PER_POLL, copied - offset)
                                    val frameSamples = buffer.copyOfRange(offset, offset + frameSize)
                                    frames.add(PcmAudioFrame(frameSamples, OboeConfig.SAMPLE_RATE_HZ))
                                    offset += frameSize
                                }
                                // The segment's own instant on the capture clock, read HERE rather
                                // than where the frames are judged: this is the moment the stream
                                // reports the segment as complete, and the delivery loop is the thread
                                // the platform documents as safe for the timestamp call. Reading it
                                // later would fold in the queueing between the two points and place
                                // the segment at a time it was already delivered, not captured.
                                val clock = OboeNative.nativeCaptureClock()
                                // The segment's end as the VAD accounted it when it finalized the
                                // segment: absolute consumed-stream samples, immune to the delivery
                                // delay between that moment and this timestamp read. This is the
                                // anchor the onset time is derived from; the clock only supplies
                                // the instant it is converted against.
                                // Routed through the injected hardware seam like every other
                                // segment field, and 0 means the native accounting is unavailable
                                // (ring overrun): a completed segment's end position is always
                                // positive, so the sentinel cannot collide with a real value.
                                val segmentEnd = hardware.getSpeechEndStreamPosition().takeIf { it > 0L }
                                emit(
                                    VoiceSegmenterResult.SpeechEnded(
                                        frames = frames,
                                        speechOnsetSample = speechOnsetSample,
                                        speechEndSample = speechEndSample,
                                        captureClock = clock,
                                        segmentEndStreamPosition = segmentEnd,
                                        // The end event's own generation: native installed THIS
                                        // event's completed snapshot at the pop, so the PCM,
                                        // onset, end and accounting fields all belong to it.
                                        utteranceGeneration = generationOut[0],
                                    ),
                                )
                            }
                        }
                    }

                    // Nothing to report: the VAD saw no event in this window. Check liveness on the
                    // same cadence, since a starved stream produces no event at all and would
                    // otherwise wait here forever while the app believes it is listening.
                    0 -> {
                        val consumed = hardware.getFramesConsumed()
                        if (consumed > framesAtLastLivenessCheck) {
                            framesAtLastLivenessCheck = consumed
                            msSinceFramesMoved = 0
                        } else {
                            msSinceFramesMoved += OboeConfig.LIVENESS_POLL_MS
                            if (msSinceFramesMoved >= OboeConfig.STARVED_AFTER_MS) {
                                Timber.e(
                                    "[VoiceCapture] mic_stream_starved: no frames consumed for %d ms; ending capture",
                                    msSinceFramesMoved,
                                )
                                // End the collection the same way a stopped stream does; the
                                // service's restart budget and recovery path decide what happens.
                                break
                            }
                        }
                    }

                    // An ordinary end: the stream was stopped.
                    -1 -> break

                    // A FAULT, reported on its own value so it cannot be mistaken for the clean end
                    // above. The native detector emits this when it is stuck speech-classified past
                    // its ceiling; the frames are discarded upstream, so completing the flow here
                    // would end the session with no error, no result and no recovery. Throwing makes
                    // it observable to the collector, which owns restarting.
                    -2 -> throw VoiceCaptureFaultException(
                        "Native VAD fault: detector stuck speech-classified past its ceiling",
                    )
                }
            }
        } finally {
            disposed = true
            onFinished(this@OboeCaptureEngine)
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Reports teardown because the flow was never collected (or the engine was stopped
     * explicitly). Idempotent with the flow's own `finally`: the owner stops native capture only
     * once, for the generation that still owns it.
     */
    fun dispose() {
        disposed = true
        // Teardown is DELEGATED, not performed here. `onFinished` hands the event to the owner, whose
        // generation check decides whether this engine still owns the stream: a stale engine whose
        // stream was replaced or released must not stop the replacement capture. An unconditional stop
        // here would double-stop the live path and let a stale teardown silence the successor -- which
        // is exactly what the owner's MicrophoneCapture controls pin.
        onFinished(this)
    }

    val isRecording: Boolean
        get() = !disposed && hardware.isCapturing()
}
