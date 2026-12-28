package au.com.shiftyjelly.pocketcasts.voicecontrol.audio

interface VoiceAudioSegmenter {
    fun process(frame: PcmAudioFrame): VoiceSegmenterResult
}

sealed interface VoiceSegmenterResult {
    data object Silence : VoiceSegmenterResult

    /**
     * The VAD raised speech onset. [startedAtMs] is the capture time of the onset frame in
     * CLOCK_MONOTONIC ms (the domain the cloud sink's tail gate renders against —
     * `SystemClock.uptimeMillis`), derived from the capture stream's own clock observation,
     * not when this event is later processed: a previous segment's recognition can delay
     * processing by seconds, and per-speech identity (one failure per interrupt) is the
     * physical onset, never the pop time.
     */
    data class SpeechStarted(val startedAtMs: Long = 0L) : VoiceSegmenterResult

    /**
     * The in-progress utterance crossed the early-wake window while still speaking.
     *
     * [utteranceGeneration] is the generation of the utterance the cutoff belongs to, straight
     * from the native event. A consumer that has moved on to a later utterance drops the event
     * instead of scoring or deciding on the wrong audio: a cutoff for utterance A arriving after
     * B started must never read B's snapshot and accept B as A.
     */
    data class SpeechContinuing(val utteranceGeneration: Long?) : VoiceSegmenterResult

    /**
     * The first silent frame after speech: the utterance may be over, but the endpoint has not been
     * decided yet.
     *
     * Reported because the cloud connection is opened here, overlapping the end-of-speech wait and
     * ASR rather than following them. [Silence] cannot carry that job -- it also describes silence
     * with no speech before it, and the engine must never open a connection for speech that was not
     * addressed to the app.
     *
     * Fires once per pause, so an utterance that pauses and resumes reports it more than once; the
     * consumer is responsible for treating repeats within one utterance as the same utterance.
     */
    data object TrailingSilenceBegan : VoiceSegmenterResult
    data class SpeechEnded(
        val frames: List<PcmAudioFrame>,
        val speechOnsetSample: Int = 0,
        /**
         * The last sample the VAD classified as speech, trailing silence excluded — not the sample at which
         * the segment closed. Defaults to 0 for segmenters that do not report it, which the engine
         * reads as "unknown" rather than "no speech".
         */
        val speechEndSample: Int = 0,
        /**
         * The capture stream's frame/time observation at the moment this segment closed, as
         * `[framePosition, timestampNs, sampleRate, observable]`, or null when the segmenter has no
         * live stream to observe.
         *
         * This is what places the segment on the same clock as the playback side: [speechOnsetSample]
         * and [speechEndSample] are offsets within `frames`, and the clock converts between that
         * position and a monotonic time, so a playback window can be compared to the instant the
         * user actually spoke rather than to a buffer offset.
         */
        val captureClock: LongArray? = null,
        /**
         * The segment's END as an absolute sample position in the VAD's own consumed-stream
         * accounting (samples consumed from capture since start), snapshotted by the native VAD at
         * the moment the segment was finalized -- NOT read afterwards from the hardware observation,
         * which can lag the segment while the callback and ring advance. Null when the accounting is
         * unavailable; consumers must treat the onset time as unknown then, never substitute the
         * observation's frame position.
         */
        val segmentEndStreamPosition: Long? = null,
        /**
         * The generation of the utterance this completed segment belongs to, as carried by its
         * end event. Native guarantees the PCM/onset/end fields of this same object ARE that
         * utterance's completed snapshot, so a consumer can rely on their pairing instead of
         * re-deriving it from shared latest-state getters.
         */
        val utteranceGeneration: Long? = null,
    ) : VoiceSegmenterResult
    data class Rejected(val reason: RejectionReason) : VoiceSegmenterResult
}

/**
 * Converts a capture-stream clock observation into the monotonic instant a sample position was
 * captured.
 *
 * `[framePosition, timestampNs, sampleRate, observable]` is one instant on the stream's monotonic
 * clock: the frame at `framePosition` was captured at `timestampNs`. A sample at stream position `p`
 * is therefore at `timestampNs + (p - framePosition) * 1e9 / sampleRate`, which is the form the
 * playback side can be compared against -- `AudioTrack.getTimestamp` reports on the same monotonic
 * timebase, so both sides land on one axis and a delay between them is a real quantity.
 *
 * Returns null when the observation is absent or the stream reports no timestamp. An absent
 * observation must stay absent: substituting the frame counter for a time would place the segment
 * confidently at an instant nothing measured.
 */
fun captureTimeNsForPosition(captureClock: LongArray?, streamPositionInSegment: Long): Long? {
    if (captureClock == null || captureClock.size < 4) return null
    val framePosition = captureClock[0]
    val timestampNs = captureClock[1]
    val sampleRate = captureClock[2]
    val observable = captureClock[3] != 0L
    if (!observable || sampleRate <= 0) return null
    return timestampNs + (streamPositionInSegment - framePosition) * 1_000_000_000L / sampleRate
}

/**
 * The monotonic instant the segment's FIRST SAMPLE (sample 0, including any pre-roll) was CAPTURED,
 * or null when the alignment is unavailable.
 *
 * The engine hands the WHOLE segment to the bleed filter, so the anchor must describe sample 0 --
 * anchoring at the speech onset instead would leave the pre-roll earlier than the supplied anchor,
 * and the correlator's window math would compound that displacement. The anchor is SAMPLE-ACCOUNTED,
 * not read from the clock: the native VAD records the absolute position of the segment's end (in the
 * ring's consumed-stream samples) when it finalizes the segment, so delivery lag -- the callback and
 * ring advancing between the segment's last sample and the delivery loop's timestamp read -- cannot
 * move it. Sample 0's stream position is `segmentEndStreamPosition - segmentSamples`, and the clock
 * observation only supplies the instant that position is converted against.
 *
 * Null when either the accounted end position or a timestamp observation is missing: an absent
 * binding must stay absent (the engine falls back to offset matching), never approximate.
 */
fun VoiceSegmenterResult.SpeechEnded.captureTimeOfSegmentStartMs(): Long? {
    val endPosition = segmentEndStreamPosition ?: return null
    val observation = captureClock ?: return null
    val segmentSamples = frames.sumOf { it.samples.size.toLong() }
    val segmentStartPosition = endPosition - segmentSamples
    return captureTimeNsForPosition(observation, segmentStartPosition)?.div(1_000_000L)
}

/**
 * The monotonic instant (ms) the segment's LAST SPEECH SAMPLE was CAPTURED — the acoustic end the
 * timing table starts from. Anchored at the SPEECH end, not the end of the retained buffer: the
 * buffer includes the trailing silence, so anchoring there places the acoustic end AFTER
 * the user stopped speaking and hides exactly the latency the table measures. The speech-end
 * sample's stream position is `segmentEndStreamPosition - totalRetainedSamples + speechEndSample`,
 * and the clock observation only supplies the instant that position is converted against.
 *
 * Null when the speech-end evidence, the accounted end position or the timestamp observation is
 * missing: an absent binding must stay absent — the timing table leaves the stage unmarked rather
 * than substituting the buffer end or "now".
 */
fun VoiceSegmenterResult.SpeechEnded.captureTimeOfSegmentEndNs(): Long? {
    val endPosition = segmentEndStreamPosition ?: return null
    val observation = captureClock ?: return null
    // 0 means the segmenter does not report the speech end — unknown, not "the first sample".
    val speechEndSample = speechEndSample.takeIf { it > 0 } ?: return null
    val totalRetainedSamples = frames.sumOf { it.samples.size.toLong() }
    val speechEndStreamPosition = endPosition - totalRetainedSamples + speechEndSample
    return captureTimeNsForPosition(observation, speechEndStreamPosition)
}

/** Milliseconds form of [captureTimeOfSegmentEndNs], for callers outside the timing table. */
fun VoiceSegmenterResult.SpeechEnded.captureTimeOfSegmentEndMs(): Long? = captureTimeOfSegmentEndNs()?.div(1_000_000L)

enum class RejectionReason {
    /**
     * Audio segment was too short to be considered valid speech
     */
    TooShort,

    /**
     * Audio signal was too weak or unclear
     */
    LowConfidence,

    /**
     * Audio processing timeout occurred
     */
    Timeout,

    /**
     * Audio route became invalid during capture
     */
    InvalidRoute,
}
