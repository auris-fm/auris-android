package au.com.shiftyjelly.pocketcasts.voicecontrol.engine

import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.InProgressUtteranceReader
import kotlinx.coroutines.delay

/**
 * SIGNAL FILTER for the barge-in onset (recognition-pipeline.md > Signal Filter).
 *
 * The segmenter's onset is RAW VAD output: the device's own answer, played over the loudspeaker,
 * can raise it. This gate decides whether an onset — and the whole utterance segment it opened —
 * is ACCEPTED SPEECH before it may interrupt a playing answer. Three cases, all against the
 * reference PCM actually submitted for playback (same bar as the iOS client):
 *
 *  1. Echo alone — never accepted: every window of the segment is gain-fitted against the
 *     aligned reference and the RESIDUAL is judged, so the answer keeps playing for the whole
 *     segment.
 *  2. Speech mixed with echo from the start — accepted: the least-squares gain absorbs the echo
 *     component, and the speech's own energy stays in the residual.
 *  3. Speech joining an echo-opened segment — accepted before the endpoint: the gate re-checks
 *     EVERY window while the segment runs, so a segment stays eligible until it ends.
 *
 * Nothing playing (no reference) means there is nothing to subtract, so the onset fires as
 * before. Each CAPTURE sample is judged exactly once: the gate tracks how far into the
 * utterance it has processed and windows forward as new capture arrives, so repeated snapshots
 * cannot stack runs and late speech past the reader's earlier prefix is still seen. The played
 * reference is re-read per window — a live answer's echo changes, and a frozen slice would
 * leave residual that is not speech. Alignment uses the same 50..500 ms acoustic-delay window
 * as the endpoint correlator; when no window aligns above [ALIGN_MIN_CORRELATION] — below the
 * correlator's own bleed threshold — the captured audio is not the device's output at that
 * delay, so the onset is accepted rather than judged. After the first alignment, later windows
 * search a bounded neighbourhood of the last offset (acoustic delay drifts slowly), falling
 * back to the full search when the local search loses the echo.
 *
 * Decision parameters, and where they come from: the residual bar [RESIDUAL_RMS_THRESHOLD]
 * (float domain, ≈655 int16) sits clearly below the segmenter's own speech bar (1500 int16) so
 * speech always clears it, and far above the exact-copy residual floor (zero). The run length
 * [REQUIRED_RUN_WINDOWS] is long enough that one misplaced window cannot fire and short enough
 * to stop the answer mid-phrase. PROVISIONAL: there are no real built-in-speaker recordings in
 * this repo to measure against; the threshold merges provisional pending device evidence
 * (answer playing on the speaker, then speech over it).
 */
class BargeInOnsetGate(
    private val inProgressUtterance: InProgressUtteranceReader,
    private val playbackBufferProvider: () -> PlaybackReference,
    /** Called once per judged window so the caller can keep diagnostics. */
    private val onPoll: (residualRms: Float, aligned: Boolean) -> Unit = { _, _ -> },
) {
    /**
     * Runs until the segment's speech is ACCEPTED (returns true — the caller may stop the
     * answer), rejected for the whole segment, or the segment's eligibility bound expires.
     * The caller cancels this at the segment's end, which ends the wait promptly.
     */
    suspend fun isAcceptedSpeech(): Boolean {
        // Nothing playing: no reference to subtract, the onset fires as before.
        if (playbackBufferProvider().samples.isEmpty()) return true

        val sampleRateHz = inProgressUtterance.sampleRateHz()
        // The reader copies the utterance from its start, so the buffer must hold the longest
        // segment the segmenter can open; a capped prefix would freeze and hide late speech.
        val snapshot = ShortArray(MAX_SEGMENT_SAMPLES * sampleRateHz)
        val header = LongArray(3)
        var generation = -1L
        var processed = 0
        var alignedOffset = -1
        var run = 0
        // The eligibility bound is a coroutine timeout, so a test's virtual clock runs the whole
        // segment without waiting real time; production gets the real bound.
        val accepted = kotlinx.coroutines.withTimeoutOrNull(MAX_SEGMENT_ELIGIBILITY_MS) {
            while (true) {
                val samples = inProgressUtterance.readSnapshot(snapshot, header)
                if (header[0] != generation) {
                    // A different utterance: nothing previously processed belongs to it.
                    generation = header[0]
                    processed = 0
                    alignedOffset = -1
                    run = 0
                }
                if (samples - processed >= WINDOW_SAMPLES) {
                    // Judge ONE new window per poll — each capture sample exactly once, so
                    // repeated snapshots cannot stack the run counter.
                    val from = processed
                    processed += WINDOW_SAMPLES
                    val window = FloatArray(WINDOW_SAMPLES) { snapshot[from + it] / 32768f }
                    // A live answer's echo changes: read the reference fresh for this window.
                    val reference = playbackBufferProvider().samples
                    if (reference.isEmpty()) return@withTimeoutOrNull true
                    alignedOffset = if (alignedOffset < 0) {
                        align(window, reference, sampleRateHz)
                    } else {
                        trackAlignment(window, reference, sampleRateHz, alignedOffset)
                    }
                    if (alignedOffset < 0) {
                        // No admissible alignment: the capture is not the device's output at any
                        // plausible acoustic delay — accepted speech, not echo.
                        return@withTimeoutOrNull true
                    }
                    val residualRms = residualRms(window, reference, alignedOffset)
                    onPoll(residualRms, true)
                    run = if (residualRms >= RESIDUAL_RMS_THRESHOLD) run + 1 else 0
                    if (run >= REQUIRED_RUN_WINDOWS) return@withTimeoutOrNull true
                }
                delay(POLL_INTERVAL_MS)
            }
            @Suppress("UNREACHABLE_CODE")
            true
        }
        // The whole segment stayed echo-only, or its eligibility expired: never accepted speech.
        return accepted == true
    }

    /**
     * Best offset of [window]'s content inside [reference], searching only the plausible
     * acoustic-delay window (50..500 ms) of the reference tail; -1 when even the best
     * normalized correlation stays below [ALIGN_MIN_CORRELATION].
     */
    private fun align(window: FloatArray, reference: FloatArray, sampleRateHz: Int): Int {
        val first = admissibleFirst(reference.size, window.size, sampleRateHz)
        val last = admissibleLast(reference.size, window.size, sampleRateHz)
        if (first < 0 || last < first) return -1
        return search(window, reference, first, last)
    }

    /**
     * Tracks a known alignment through the next window: the acoustic delay drifts slowly, so a
     * bounded neighbourhood of the last offset is searched first — cheap per window — and the
     * full delay window only when the echo is lost there.
     */
    private fun trackAlignment(window: FloatArray, reference: FloatArray, sampleRateHz: Int, lastOffset: Int): Int {
        val first = admissibleFirst(reference.size, window.size, sampleRateHz)
        val last = admissibleLast(reference.size, window.size, sampleRateHz)
        if (first < 0 || last < first) return -1
        val near = (lastOffset - ALIGN_TRACK_SAMPLES).coerceAtLeast(first)
        val far = (lastOffset + ALIGN_TRACK_SAMPLES).coerceAtMost(last)
        val found = search(window, reference, near, far)
        return if (found >= 0) found else search(window, reference, first, last)
    }

    private fun admissibleFirst(referenceSize: Int, windowSize: Int, sampleRateHz: Int): Int =
        ((referenceSize - windowSize).coerceAtLeast(0) - (MAX_DELAY_SECONDS * sampleRateHz).toInt()).coerceAtLeast(0)

    private fun admissibleLast(referenceSize: Int, windowSize: Int, sampleRateHz: Int): Int =
        ((referenceSize - windowSize).coerceAtLeast(0) - (MIN_DELAY_SECONDS * sampleRateHz).toInt())
            .coerceAtMost((referenceSize - windowSize).coerceAtLeast(0))

    /** Best normalized-correlation offset in [first, last]; -1 when the best stays under the bar. */
    private fun search(window: FloatArray, reference: FloatArray, first: Int, last: Int): Int {
        var bestOffset = -1
        var bestCorrelation = 0f
        for (offset in first..last) {
            val correlation = normalizedCorrelation(window, reference, offset)
            if (correlation > bestCorrelation) {
                bestCorrelation = correlation
                bestOffset = offset
            }
        }
        return if (bestCorrelation >= ALIGN_MIN_CORRELATION) bestOffset else -1
    }

    /** Least-squares gain (clamped 0..2) of the aligned reference slice over the window, then the residual's RMS. */
    private fun residualRms(window: FloatArray, reference: FloatArray, offset: Int): Float {
        var cross = 0f
        var refEnergy = 0f
        for (i in window.indices) {
            val r = reference[offset + i]
            cross += window[i] * r
            refEnergy += r * r
        }
        val gain = if (refEnergy > 0f) (cross / refEnergy).coerceIn(0f, 2f) else 0f
        var energy = 0f
        for (i in window.indices) {
            val residual = window[i] - gain * reference[offset + i]
            energy += residual * residual
        }
        return kotlin.math.sqrt(energy / window.size)
    }

    private fun normalizedCorrelation(window: FloatArray, reference: FloatArray, offset: Int): Float {
        var cross = 0f
        var windowEnergy = 0f
        var referenceEnergy = 0f
        for (i in window.indices) {
            val w = window[i]
            val r = reference[offset + i]
            cross += w * r
            windowEnergy += w * w
            referenceEnergy += r * r
        }
        if (windowEnergy <= 0f || referenceEnergy <= 0f) return 0f
        return cross / kotlin.math.sqrt(windowEnergy * referenceEnergy)
    }

    private companion object {
        /** 100 ms at 16 kHz — the correlator's minimum meaningful window. */
        const val WINDOW_SAMPLES = 1_600
        /** Poll cadence; a window is judged at most every [POLL_INTERVAL_MS]. */
        const val POLL_INTERVAL_MS = 20L
        /** Residual RMS bar, float domain (≈655 int16). See the class comment for its origin. */
        const val RESIDUAL_RMS_THRESHOLD = 0.02f
        /** Consecutive above-bar windows required before the onset fires. */
        const val REQUIRED_RUN_WINDOWS = 3
        /** Acoustic-delay window, shared with [PlaybackCrossCorrelator]. */
        const val MIN_DELAY_SECONDS = 0.05f
        const val MAX_DELAY_SECONDS = 0.5f
        /** Below this alignment quality the capture is not treated as the device's echo at all. */
        const val ALIGN_MIN_CORRELATION = 0.3f
        /** How far a tracked alignment may drift before the full delay window is searched again. */
        const val ALIGN_TRACK_SAMPLES = 800
        /** The longest segment the segmenter can open (its own 5 s cap), so no capture is hidden. */
        const val MAX_SEGMENT_SAMPLES = 5
        /** A segment stays eligible at most this long even if its end event is never observed. */
        const val MAX_SEGMENT_ELIGIBILITY_MS = 30_000L
    }
}
