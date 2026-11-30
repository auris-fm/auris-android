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
 * leave residual that is not speech.
 *
 * LAG IS PER CAPTURE WINDOW, and the judge is RENDERED audio. The caller supplies the
 * reference through [OnsetReferenceProvider] — the window that has actually sounded, per the
 * player's render timestamp, never queued PCM. The first judged window pairs a CAPTURE INSTANT
 * with the rendered end that reference reports; every later window's echo position is derived
 * from that one pairing (`echo position = anchored end − window lag − delay`, against the
 * current window's own start position), so a delayed poll, a batched snapshot, a buffered
 * route, or a rendered observation that falls behind the submitted tail cannot skew the lag —
 * an echo that has sounded is found where its lag puts it, nowhere else.
 *
 * The DELAY window is anchored on the route's reported output latency ([outputLatencyMsProvider],
 * re-read every window so a route change re-anchors without state): `[latency−250 ms, latency+250 ms]`
 * when a latency is reported, else the built-in default `[50 ms, 500 ms]` — the same range as the
 * endpoint correlator. Window sizes are PROVISIONAL estimates: ±250 ms covers the reported
 * latency's error on external routes plus the acoustic tail; no measured corpus exists in this
 * repo to size them from.
 *
 * When no alignment is found — the echo sits outside the whole anchored window, or is fully
 * cancelled by platform AEC — the window is judged on MIC ENERGY alone (gain ≈ 0 residual).
 * That neither fires at once nor breaks the run: low-level echo outside the window keeps the
 * answer playing, while speech that the echo filter cancelled still accumulates its run and
 * fires. Alignment quality below [ALIGN_MIN_CORRELATION] — the correlator's own bleed
 * threshold — counts as no fit.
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
    /**
     * The monotonic capture instant of an utterance-relative sample, on the same clock the
     * reference's positions use. This is the shared-clock pairing the positioned path needs:
     * each window's echo position is derived from ITS OWN capture instant against the rendered
     * reference's timestamp, so a stale render observation biases one window's search, never
     * the segment. Null (or a null instant) keeps the tail-anchored offset matching.
     */
    private val captureInstantMs: UtteranceCaptureInstantMs? = null,
    /**
     * The route's reported output latency in ms, anchoring the acoustic window on the
     * TAIL-ANCHORED fallback path only — the positioned (rendered-timestamp) path already
     * describes presentation, so route latency is never subtracted there. Null when unknown.
     */
    private val outputLatencyMsProvider: () -> Long? = { null },
    /** Called once per judged window so the caller can keep diagnostics. */
    private val onPoll: (residualRms: Float, aligned: Boolean) -> Unit = { _, _ -> },
) {
    /** The acoustic delay fitted for the previous window, in samples; the tracked search starts from it. */
    private var fittedDelaySamples = -1

    /**
     * Runs until the segment's speech is ACCEPTED (returns true — the caller may stop the
     * answer), rejected for the whole segment, or the segment's eligibility bound expires.
     * The caller cancels this at the segment's end, which ends the wait promptly.
     */
    suspend fun isAcceptedSpeech(): Boolean {
        // Nothing playing: no reference to subtract, the onset fires as before.
        if (playbackBufferProvider().samples.isEmpty()) return true

        val sampleRateHz = inProgressUtterance.sampleRateHz()
        // Header-only probe: the gate reads the ACTIVE generation's PCM by cursor, so no fixed
        // prefix can freeze under a long utterance -- speech joining after any length of echo
        // still reaches the judge.
        val header = LongArray(3)
        val headerProbe = ShortArray(1)
        var generation = -1L
        var processed = 0
        var run = 0
        // The eligibility bound is a coroutine timeout, so a test's virtual clock runs the whole
        // segment without waiting real time; production gets the real bound.
        val accepted = kotlinx.coroutines.withTimeoutOrNull(MAX_SEGMENT_ELIGIBILITY_MS) {
            while (true) {
                inProgressUtterance.readSnapshot(headerProbe, header)
                if (header[0] != generation) {
                    // A different utterance: nothing previously processed belongs to it, not
                    // even the fitted delay the tracked search would start from.
                    generation = header[0]
                    processed = 0
                    run = 0
                    fittedDelaySamples = -1
                }
                if (header[2] - processed >= WINDOW_SAMPLES) {
                    // Judge ONE new window per poll — each capture sample exactly once, so
                    // repeated snapshots cannot stack the run counter. The window comes from a
                    // cursor read of the active generation, not a fixed prefix.
                    val from = processed
                    val windowPcm = ShortArray(WINDOW_SAMPLES)
                    val got = inProgressUtterance.readRange(generation, from, windowPcm)
                    if (got >= WINDOW_SAMPLES) {
                        processed += WINDOW_SAMPLES
                        val window = FloatArray(WINDOW_SAMPLES) { windowPcm[it] / 32768f }
                        // A live answer's echo changes: read the reference fresh for this window.
                        val reference = playbackBufferProvider()
                        if (reference.samples.isEmpty()) return@withTimeoutOrNull true
                        val placed = locate(window, reference, sampleRateHz, from, generation)
                        if (placed >= 0) {
                            val residual = residualRms(window, reference.samples, placed)
                            onPoll(residual, true)
                            run = if (residual >= RESIDUAL_RMS_THRESHOLD) run + 1 else 0
                        } else if (placed == UNPLACEABLE) {
                            // The window could not be placed against the reference at all — the
                            // reference is short, or the window's echo has left the retained PCM.
                            // That says nothing about speech: break the run rather than judge the
                            // frame's loudness, which pure echo would pass.
                            onPoll(0f, false)
                            run = 0
                        } else {
                            // Placeable, no fit: judge the window on mic energy alone — neither
                            // fires at once nor breaks the run (see the class comment).
                            val mic = windowRms(window)
                            onPoll(mic, false)
                            run = if (mic >= RESIDUAL_RMS_THRESHOLD) run + 1 else 0
                        }
                        if (run >= REQUIRED_RUN_WINDOWS) return@withTimeoutOrNull true
                    }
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
     * Where this window's echo sits in THIS reference. With a position AND a shared-clock
     * capture instant, the lag is per window from positions: `echo position = the window's own
     * capture instant − the acoustic delay − the reference's start position` — the rendered
     * timestamps already describe presentation, so no route latency is subtracted here. With
     * no position or no instant, the search anchors at the reference tail, as the endpoint
     * correlator does, over the route-latency-anchored acoustic window. A range wholly outside
     * the retained PCM, or a reference shorter than one window, is UNPLACEABLE — bounds are
     * clipped, never fabricated against an edge. Returns the offset, [NO_FIT], or [UNPLACEABLE].
     */
    private fun locate(
        window: FloatArray,
        reference: PlaybackReference,
        sampleRateHz: Int,
        windowStartSamples: Int,
        utteranceGeneration: Long,
    ): Int {
        val samples = reference.samples
        if (samples.size < window.size) return UNPLACEABLE
        val maxOffset = samples.size - window.size
        val position = reference.startPositionMs
        val instant = if (position != null) captureInstantMs?.instantMs(utteranceGeneration, windowStartSamples.toLong()) else null
        if (position != null && instant != null) {
            val instantSamples = msToSamples(instant, sampleRateHz)
            val positionSamples = msToSamples(position, sampleRateHz)
            return place(window, samples, maxOffset,
                offsetAt = { delay -> instantSamples - delay - positionSamples },
                delayAt = { offset -> instantSamples - positionSamples - offset },
                delayLowMs = DEFAULT_DELAY_LOW_MS,
                delayHighMs = DEFAULT_DELAY_HIGH_MS,
                sampleRateHz = sampleRateHz,
            )
        }
        val latency = outputLatencyMsProvider()
        return place(window, samples, maxOffset,
            offsetAt = { delay -> maxOffset - delay },
            delayAt = { offset -> maxOffset - offset },
            delayLowMs = delayLowMs(latency),
            delayHighMs = delayHighMs(latency),
            sampleRateHz = sampleRateHz,
        )
    }

    /**
     * Search [delayLowMs, delayHighMs] mapped through [offsetAt]; track the fitted delay; break
     * to the full admissible range when the narrow search loses the fit. [delayAt] inverts [offsetAt].
     */
    private fun place(
        window: FloatArray,
        samples: FloatArray,
        maxOffset: Int,
        offsetAt: (Int) -> Int,
        delayAt: (Int) -> Int,
        delayLowMs: Long,
        delayHighMs: Long,
        sampleRateHz: Int,
    ): Int {
        val delayLowSamples = msToSamples(delayLowMs, sampleRateHz)
        val delayHighSamples = msToSamples(delayHighMs, sampleRateHz)
        val rawHigh = offsetAt(delayLowSamples)
        val rawLow = offsetAt(delayHighSamples)
        if (rawHigh < 0 || rawLow > maxOffset) return UNPLACEABLE
        val low = rawLow.coerceAtLeast(0)
        val high = rawHigh.coerceAtMost(maxOffset)
        // Cheap first: the delay fitted for the previous window, mapped to this window's own lag.
        if (fittedDelaySamples >= 0) {
            val expected = offsetAt(fittedDelaySamples)
            val near = (expected - ALIGN_TRACK_SAMPLES).coerceAtLeast(low)
            val far = (expected + ALIGN_TRACK_SAMPLES).coerceAtMost(high)
            if (far >= near) {
                val found = search(window, samples, near, far)
                if (found >= 0) {
                    fittedDelaySamples = delayAt(found)
                    return found
                }
            }
        }
        // Full admissible range: every admissible delay, mapped to this window's positions.
        val found = search(window, samples, low, high)
        if (found >= 0) fittedDelaySamples = delayAt(found)
        return found
    }

    private fun delayLowMs(latency: Long?): Long = latency?.let { (it - LATENCY_WINDOW_MS).coerceAtLeast(20L) } ?: DEFAULT_DELAY_LOW_MS
    private fun delayHighMs(latency: Long?): Long = latency?.let { it + LATENCY_WINDOW_MS } ?: DEFAULT_DELAY_HIGH_MS
    private fun msToSamples(ms: Long, sampleRateHz: Int): Int = (ms * sampleRateHz / 1000L).toInt()

    /** RMS of the window itself — the residual when no reference slice is subtracted. */
    private fun windowRms(window: FloatArray): Float {
        var energy = 0f
        for (v in window) energy += v * v
        return kotlin.math.sqrt(energy / window.size)
    }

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
        /** A placeable window with no credible fit: the caller judges mic energy. */
        private const val NO_FIT = -1
        /** A window that cannot be placed at all: the caller breaks the run, judging nothing. */
        private const val UNPLACEABLE = -2
        /** 100 ms at 16 kHz — the correlator's minimum meaningful window. */
        const val WINDOW_SAMPLES = 1_600
        /** Poll cadence; a window is judged at most every [POLL_INTERVAL_MS]. */
        const val POLL_INTERVAL_MS = 20L
        /** Residual RMS bar, float domain (≈655 int16). See the class comment for its origin. */
        const val RESIDUAL_RMS_THRESHOLD = 0.02f
        /** Consecutive above-bar windows required before the onset fires. */
        const val REQUIRED_RUN_WINDOWS = 3
        /** Default acoustic-delay window (built-in speaker), shared with [PlaybackCrossCorrelator]. */
        const val DEFAULT_DELAY_LOW_MS = 50L
        const val DEFAULT_DELAY_HIGH_MS = 500L
        /** How far the anchored search reaches around the route's reported latency. PROVISIONAL. */
        const val LATENCY_WINDOW_MS = 250L
        /** Below this alignment quality the capture is not treated as the device's echo at all. */
        const val ALIGN_MIN_CORRELATION = 0.3f
        /** How far a tracked alignment may drift before the anchored range is searched again. */
        const val ALIGN_TRACK_SAMPLES = 800
        /** The longest segment the segmenter can open (its own 5 s cap), so no capture is hidden. */
        /** A segment stays eligible at most this long even if its end event is never observed. */
        const val MAX_SEGMENT_ELIGIBILITY_MS = 30_000L
    }
}
