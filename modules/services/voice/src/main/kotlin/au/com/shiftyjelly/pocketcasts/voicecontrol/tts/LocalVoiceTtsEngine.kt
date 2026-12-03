package au.com.shiftyjelly.pocketcasts.voicecontrol.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Job

/**
 * Seam over the native `OfflineTts` so engine logic is unit-testable without
 * the JNI library. The production wrapper is [SherpaOfflineTts].
 */
interface NativeOfflineTts {
    val sampleRate: Int

    /**
     * Generates audio for [text]. [callback] receives generated chunks and
     * returns 1 to continue, 0 to stop generation early (superseded or
     * cancelled job). Passing null callback generates without progress checks.
     */
    fun generate(text: String, sid: Int, speed: Float, numSteps: Int, language: String, callback: ((FloatArray) -> Int)?): FloatArray

    fun release()
}

/** Production wrapper over the vendored sherpa-onnx Kotlin API. */
class SherpaOfflineTts(modelDir: File, numThreads: Int = 2) : NativeOfflineTts {

    private val tts = OfflineTts(
        config = OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                supertonic = OfflineTtsSupertonicModelConfig(
                    durationPredictor = File(modelDir, "duration_predictor.int8.onnx").absolutePath,
                    textEncoder = File(modelDir, "text_encoder.int8.onnx").absolutePath,
                    vectorEstimator = File(modelDir, "vector_estimator.int8.onnx").absolutePath,
                    vocoder = File(modelDir, "vocoder.int8.onnx").absolutePath,
                    ttsJson = File(modelDir, "tts.json").absolutePath,
                    unicodeIndexer = File(modelDir, "unicode_indexer.bin").absolutePath,
                    voiceStyle = File(modelDir, "voice.bin").absolutePath,
                ),
                numThreads = numThreads,
                debug = false,
            ),
        ),
    )

    override val sampleRate: Int get() = tts.sampleRate()

    override fun generate(text: String, sid: Int, speed: Float, numSteps: Int, language: String, callback: ((FloatArray) -> Int)?): FloatArray {
        val config = GenerationConfig(
            sid = sid,
            speed = speed,
            numSteps = numSteps,
            extra = mapOf("lang" to language),
        )
        return if (callback != null) {
            tts.generateWithConfigAndCallback(text, config, callback)
        } else {
            tts.generateWithConfig(text, config)
        }.samples
    }

    override fun release() = tts.release()
}

/**
 * Playback seam so unit tests can observe stop/drain behaviour without an
 * `AudioTrack` (which a JVM unit test cannot construct).
 *
 * [play] blocks until the queued frames have PLAYED OUT (not merely written),
 * the caller's [stopCheck] turns true, or [stop] was called. [onWritten] is
 * called with the exclusive end index of each accepted chunk as it is queued,
 * so the caller can record a playback-buffer reference while audio renders.
 */
interface LocalAudioSink {
    fun play(
        samples: FloatArray,
        sampleRate: Int,
        stopCheck: () -> Boolean = { false },
        onWritten: (Int) -> Unit = {},
    ): Int

    /** Stops playback immediately, dropping queued audio. Returns frames played before the stop. */
    fun stop(): Int

    fun release()
}

/**
 * The drain policy, extracted from the AudioTrack sink so the "head behind
 * the write count" and interruption cases are unit-testable on the JVM.
 * Draining is complete only when the track's playback head has reached the
 * number of frames actually WRITTEN — comparing against the head read before
 * the writes would end the drain before any audio played.
 */
class DrainWatcher(private val writtenFrames: Int) {
    /** True while the sink must keep waiting (audio still queued or playing). */
    fun shouldKeepWaiting(headPosition: Int): Boolean = headPosition < writtenFrames
}

/**
 * The track operations the sink needs, so the sink's cleanup ordering is
 * testable at the seam (a throwing write/play and a release record) without a
 * real AudioTrack.
 */
interface TrackHandle {
    fun play()
    fun write(samples: FloatArray, offsetInFrames: Int, sizeInFrames: Int): Int
    val playbackHeadPosition: Int
    fun pause()
    fun flush()
    fun stop()
    fun release()
}

/** The real track: forwards to the platform `AudioTrack` (blocking float writes). */
private class AudioTrackHandle(private val t: AudioTrack) : TrackHandle {
    override fun play() = t.play()
    override fun write(samples: FloatArray, offsetInFrames: Int, sizeInFrames: Int): Int = t.write(samples, offsetInFrames, sizeInFrames, AudioTrack.WRITE_BLOCKING)
    override val playbackHeadPosition: Int get() = t.playbackHeadPosition
    override fun pause() = t.pause()
    override fun flush() = t.flush()
    override fun stop() = t.stop()
    override fun release() = t.release()
}

/** Real sink: float PCM through an `AudioTrack` with usage MEDIA (spec arch/android.md). */
class AudioTrackLocalAudioSink(
    @Suppress("unused") private val context: Context,
    /**
     * Track-construction seam for controls: a test can supply a track handle
     * that throws from write or play and records release, making the
     * finally-cleanup observable at the instance boundary. Null uses real
     * AudioTrack construction — production behavior is the same code path
     * with the default null.
     */
    private val trackHandleFactory: ((Int) -> TrackHandle?)? = null,
) : LocalAudioSink {

    private var track: TrackHandle? = null

    @Volatile private var stopRequested = false

    private fun buildTrack(sampleRate: Int): TrackHandle? {
        val factory = trackHandleFactory
        if (factory != null) return factory.invoke(sampleRate)
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_FLOAT,
        ).coerceAtLeast(sampleRate / 4)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(minBuf)
            .build()
            .let(::AudioTrackHandle)
    }

    override fun play(
        samples: FloatArray,
        sampleRate: Int,
        stopCheck: () -> Boolean,
        onWritten: (Int) -> Unit,
    ): Int {
        stopRequested = false
        val t = buildTrack(sampleRate) ?: throw IllegalStateException("AudioTrack construction failed")
        track = t
        var written = 0
        try {
            t.play()
            // Small blocking chunks: each write is bounded, so a stop or a
            // cancelled caller is noticed between chunks instead of inside a
            // full-utterance blocking write.
            val chunk = (sampleRate / 10).coerceAtLeast(256)
            while (written < samples.size && !stopRequested && !stopCheck()) {
                val n = t.write(samples, written, minOf(chunk, samples.size - written))
                if (n <= 0) break
                written += n
                onWritten(written)
            }
            // Drain: wait until the head reaches what was actually WRITTEN, not a
            // target captured before the writes (the blocking writes above queue
            // everything, so a pre-write head read would already read as complete).
            val drain = DrainWatcher(written)
            while (drain.shouldKeepWaiting(t.playbackHeadPosition) && !stopRequested && !stopCheck()) {
                SystemClock.sleep(20)
            }
            val played = t.playbackHeadPosition.coerceAtLeast(0).coerceAtMost(written)
            return played
        } finally {
            // EXCEPTION-SAFE cleanup: play is the ONE owner, and it releases the
            // track on every exit path — success, stop, cancellation, or a write/
            // play error — so a playback failure can never leak the track.
            stopRequested = true
            runCatching {
                t.pause()
                t.flush()
                t.stop()
            }
            t.release()
            if (track === t) track = null
        }
    }

    override fun stop(): Int {
        val t = track ?: return 0
        stopRequested = true
        val played = t.playbackHeadPosition
        runCatching {
            t.pause()
            t.flush()
        }
        return played
    }

    override fun release() {
        stop()
    }
}

/**
 * The local voice engine (spec tts.md; arch/android.md §Local voice).
 *
 * One worker thread runs generation and playback from a PRIORITY queue:
 * foreground-first — real speech and native teardown sit in the priority slot
 * the worker checks before every queued prefill phrase, so speech never waits
 * behind background generation. Real speech also invalidates everything older
 * AT ADMISSION — before it reaches the worker — so an in-flight generation's
 * progress callback stops the native call, an in-flight playback is stopped
 * through the sink, and both the running and the queued prefill phrases are
 * dead before speech starts. Every ticket is re-checked BEFORE native
 * generation begins, not only inside its callback. Cancellation of the
 * calling job propagates through synthesis (the callback checks the job) and
 * playback (the sink's stop check) and is rethrown, never turned into a
 * system-voice fallback.
 *
 * Per [TtsEngine.speak]: returns false when the model is not loaded or the job
 * was superseded or generation failed with empty audio (caller falls back);
 * throws [TtsPlaybackIncompleteException] when playback did not drain.
 */
class LocalVoiceTtsEngine(
    private val nativeTts: NativeOfflineTts,
    private val audioSink: LocalAudioSink,
    private val phraseCache: PhraseCache = PhraseCache(),
    private val modelName: String = LocalVoiceModels.SUPER_TONIC_RELEASE_NAME,
    private val speakerId: Int = LocalVoiceModels.SPEAKER_ID,
    private val playbackBufferRecorder: au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder? = null,
    /** Queue seam for tests: a blocking subclass pauses submit at the enqueue. */
    private val taskQueue: java.util.concurrent.BlockingQueue<WorkerTask>? = null,
    /**
     * The local native engine is driven by a RAW worker thread, which an
     * injected coroutine dispatcher cannot own or observe. Tests inject a
     * thread factory instead: the production default is a plain named daemon
     * thread, and a test can capture the exact instance to assert its
     * lifetime.
     */
    private val workerThreadFactory: ((Runnable) -> Thread)? = null,
) : TtsEngine,
    SupersessionAwareLocalTts {

    /**
     * One unit of the engine worker's queue: lower priority runs first; seq
     * keeps FIFO within a priority. Top-level (internal) so tests can hand the
     * engine a blocking queue subclass.
     */
    class WorkerTask(
        val priority: Int,
        val seq: Long,
        val block: () -> Unit,
        /** Called when release skips the queued task without running it. */
        val settleWhenSkipped: (() -> Unit)? = null,
        val isTeardownSentinel: Boolean = false,
    ) : Comparable<WorkerTask> {
        override fun compareTo(other: WorkerTask): Int = if (priority != other.priority) priority - other.priority else (seq - other.seq).toInt()
    }

    /**
     * The single worker thread and its priority queue. Foreground-first:
     * speech (and native teardown) enter at [PRIORITY_FOREGROUND], prefill at
     * [PRIORITY_PREFILL], so the worker never starts a prefill phrase while a
     * foreground task is queued — and the ticket re-check kills a phrase that
     * was queued before speech was admitted.
     */
    /**
     * Task queue seam: tests pass a blocking queue subclass to pause submit
     * exactly AT the enqueue, inside the admission lock. Production default:
     * a plain priority queue.
     */
    private val queue: java.util.concurrent.BlockingQueue<WorkerTask> =
        taskQueue ?: java.util.concurrent.PriorityBlockingQueue()
    private var taskSeq = 0L

    private val workerThread = (workerThreadFactory ?: { r: Runnable ->
        Thread(r, "local-voice-tts")
    }).invoke(
        {
            while (true) {
                val task = runCatching { queue.take() }.getOrNull() ?: break
                runCatching { task.block() }
                // Worker lifetime ends with the engine: the release sentinel
                // (native destroy) is the LAST task admitted — once it runs,
                // the loop exits instead of parking forever. Exactly once.
                if (task.isTeardownSentinel) break
            }
        },
    ).apply {
        isDaemon = true
        start()
    }

    /**
     * ONE admission boundary: the released check and the enqueue are one
     * critical section under [lock], so a submit can never slip past a
     * concurrent release's close-drain-sentinel. False after release.
     */
    private fun submit(priority: Int, settleWhenSkipped: (() -> Unit)? = null, block: () -> Unit): Boolean = synchronized(lock) {
        if (released) return false
        queue.add(WorkerTask(priority, ++taskSeq, block, settleWhenSkipped))
        true
    }

    /**
     * The one verdict helper: SUPERSEDED means "a newer speak replaced me"
     * (no fallback), RELEASED means "the engine went away" (fallback to the
     * system voice), null means still current.
     */
    private fun verdict(my: Int): LocalSpeakOutcome? = synchronized(lock) {
        when {
            generation != my -> LocalSpeakOutcome.SUPERSEDED
            released -> LocalSpeakOutcome.RELEASED
            else -> null
        }
    }

    private val lock = Any()

    /** Generation counter: a newer speak() supersedes everything older, at admission. */
    @Volatile private var generation = 0

    @Volatile private var released = false

    override suspend fun warmUp(language: String) {
        // The engine object is loaded by the routing layer before this engine is
        // constructed, so warm-up only needs to prefill fixed lines.
        prefill(PREFILL_PHRASES, TtsVoiceMapping.primarySubtag(language))
    }

    /**
     * Queues [texts] for background generation into the phrase cache, ONE
     * worker task per phrase — so real speech admitted between phrases runs
     * before the remaining phrases instead of behind the whole queue.
     */
    override fun prefill(texts: List<String>, language: String) {
        for (text in texts) {
            submit(PRIORITY_PREFILL) {
                if (released) return@submit
                generateIntoCache(PrefillJob(text, language))
            }
        }
    }

    private data class PrefillJob(val text: String, val language: String)

    private fun generateIntoCache(job: PrefillJob) {
        val atGeneration = synchronized(lock) { generation }
        val cached = phraseCache.get(modelName, job.text, speakerId)
        if (cached != null) return
        // Ticket re-check BEFORE native generation starts: the phrase may have
        // queued before speech was admitted; the priority slot already made it
        // wait, and a stale ticket means it must never call into the native
        // engine at all.
        if (synchronized(lock) { generation != atGeneration || released }) return
        val samples = nativeTts.generate(
            job.text,
            speakerId,
            1.0f,
            NUM_STEPS,
            job.language,
            callback = { _ ->
                // A real speak admitted while this phrase generates supersedes it.
                if (synchronized(lock) { generation != atGeneration || released }) 0 else 1
            },
        )
        synchronized(lock) {
            // A superseded prefill is discarded.
            if (released || generation != atGeneration) return
            if (samples.isNotEmpty()) {
                phraseCache.put(modelName, job.text, speakerId, PhraseCache.Entry(samples, nativeTts.sampleRate))
            }
        }
    }

    override suspend fun speak(text: String, language: String): Boolean = when (speakOrSuperseded(text, language)) {
        LocalSpeakOutcome.PLAYED -> true

        // A superseded utterance reports "did not speak" without triggering
        // a routing fallback (the newer utterance is already speaking).
        LocalSpeakOutcome.SUPERSEDED -> false

        // FAILED and RELEASED both report "did not speak"; RELEASED is the
        // engine-gone case, which the ROUTER treats as a local failure and
        // falls back on — plain speak() has no router, so just false.
        LocalSpeakOutcome.FAILED -> false
        LocalSpeakOutcome.RELEASED -> false
    }

    /** The three-way outcome the routing layer needs (superseded ≠ failure). */
    override suspend fun speakOrSuperseded(text: String, language: String): LocalSpeakOutcome {
        // INVALIDATE ON ADMISSION — before this utterance reaches the worker:
        // a generation in flight stops through its progress callback, playback
        // in flight is stopped through the sink, and queued prefill phrases
        // never run ahead of this utterance. Without this, the newer call
        // would queue behind the single worker and the older utterance would
        // run to completion first.
        val myGeneration = synchronized(lock) {
            generation += 1
            generation
        }
        audioSink.stop()
        // The caller's job: a renderer cancellation must reach the blocking
        // native callback and the blocking sink even though neither runs on
        // this dispatcher.
        val myJob = coroutineContext[Job]
        // Foreground-first: the utterance runs in the priority slot, ahead of
        // any queued prefill phrase; a ticket check before generation start
        // kills a job superseded or cancelled while it waited in the queue.
        val outcome = kotlinx.coroutines.CompletableDeferred<LocalSpeakOutcome>()
        val admitted = submit(PRIORITY_FOREGROUND, settleWhenSkipped = { outcome.complete(verdict(myGeneration) ?: LocalSpeakOutcome.SUPERSEDED) }) {
            val v = verdict(myGeneration)
            if (v != null || myJob?.isCancelled == true) {
                if (myJob?.isCancelled == true) {
                    outcome.completeExceptionally(kotlinx.coroutines.CancellationException("utterance cancelled before generation"))
                } else {
                    outcome.complete(v!!)
                }
                return@submit
            }
            try {
                outcome.complete(runUtterance(text, language, myGeneration, myJob))
            } catch (t: Throwable) {
                outcome.completeExceptionally(t)
            }
        }
        if (!admitted) {
            // Refused because the engine was released: a RELEASED outcome —
            // the router falls back to the system voice.
            outcome.complete(LocalSpeakOutcome.RELEASED)
        }
        return outcome.await()
    }

    /** The cached-hit or generate-then-play path; runs on the worker thread. */
    private fun runUtterance(text: String, language: String, myGeneration: Int, myJob: Job?): LocalSpeakOutcome {
        val cached = phraseCache.get(modelName, text, speakerId)
        if (cached != null) {
            return playOrOutcome(cached.samples, cached.sampleRate, myGeneration, myJob)
        }
        val samples = nativeTts.generate(
            text,
            speakerId,
            1.0f,
            NUM_STEPS,
            language,
            callback = { _ ->
                // Progress callback stops generation once superseded or
                // released, or the calling job was cancelled.
                if (verdict(myGeneration) != null || myJob?.isCancelled == true) 0 else 1
            },
        )
        // The rate is read BEFORE the final locked decision: the fixed path
        // never blocks inside the retirement lock.
        val rate = nativeTts.sampleRate
        // Verdict, cancellation and the cache insertion are ONE critical
        // section under the engine lock — the same lock engine retirement
        // (release) takes — exactly like prefill's insert: a release that
        // retires the engine and evicts the model between a verdict check
        // and the put must never let the retired worker re-insert samples
        // under a key a successor utterance resolves. (Reentrant monitor:
        // verdict synchronizes on the same lock.)
        val decision = synchronized(lock) {
            val v = verdict(myGeneration)
            when {
                // RELEASED/SUPERSEDED here is spec's memory-warning case: the
                // answer was being generated when the engine went away; the
                // router falls back.
                v != null -> GenerationDecision.Outcome(v)
                myJob?.isCancelled == true -> GenerationDecision.Cancelled
                samples.isEmpty() -> GenerationDecision.Outcome(LocalSpeakOutcome.FAILED)
                else -> {
                    phraseCache.put(modelName, text, speakerId, PhraseCache.Entry(samples, rate))
                    GenerationDecision.Proceed
                }
            }
        }
        return when (decision) {
            is GenerationDecision.Outcome -> decision.outcome
            GenerationDecision.Cancelled ->
                throw kotlinx.coroutines.CancellationException("utterance cancelled during generation")
            GenerationDecision.Proceed -> playOrOutcome(samples, rate, myGeneration, myJob)
        }
    }

    /** Renders a playback-buffer reference for the signal filter (platform-path parity). */
    private fun recordReference(samples: FloatArray, fromInclusive: Int, toExclusive: Int, sampleRate: Int, admission: au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder.Admission?) {
        val recorder = playbackBufferRecorder ?: return
        val accepted = admission ?: return
        if (toExclusive <= fromInclusive) return
        val slice = resampleFloat(samples, fromInclusive, toExclusive, sampleRate, REFERENCE_RATE_HZ)
        recorder.write(slice, admission = accepted)
    }

    private fun playOrOutcome(
        samples: FloatArray,
        sampleRate: Int,
        myGeneration: Int,
        myJob: Job?,
    ): LocalSpeakOutcome {
        val recorder = playbackBufferRecorder
        val admission = recorder?.openAdmission(PRODUCER_BASE + myGeneration)
        var recordedTo = 0
        try {
            val played = audioSink.play(
                samples,
                sampleRate,
                stopCheck = {
                    verdict(myGeneration) != null || myJob?.isCancelled == true
                },
                onWritten = { to ->
                    recordReference(samples, recordedTo, to, sampleRate, admission)
                    recordedTo = to
                },
            )
            val v = verdict(myGeneration)
            if (v != null) return v
            if (myJob?.isCancelled == true) throw kotlinx.coroutines.CancellationException("utterance cancelled during playback")
            if (played < samples.size) {
                throw TtsPlaybackIncompleteException(
                    framesWritten = samples.size,
                    framesPlayed = played,
                )
            }
            return LocalSpeakOutcome.PLAYED
        } finally {
            if (recorder != null && admission != null) recorder.retireProducer(admission)
        }
    }

    /** Stops current playback and invalidates any in-flight generation (renderer interruption). */
    override fun interrupt() {
        synchronized(lock) { generation += 1 }
        audioSink.stop()
    }

    override fun release() {
        val skipped: List<WorkerTask>
        synchronized(lock) {
            if (released) return
            // No generation bump: a stopped check must be able to tell "a
            // newer speak replaced me" (SUPERSEDED) from "the engine went
            // away" (RELEASED), and it reads `released` directly.
            released = true
            // Close admission, drain and enqueue the sentinel in the SAME
            // critical section: every task ever added is either run by the
            // worker or returned by this drain, and the sentinel is the last
            // add there will ever be — one native destroy, on the worker,
            // after the running task has left the handle.
            skipped = ArrayList<WorkerTask>().also { queue.drainTo(it) }
            queue.add(WorkerTask(PRIORITY_FOREGROUND, ++taskSeq, { nativeTts.release() }, isTeardownSentinel = true))
        }
        audioSink.stop()
        // Settle drained utterances outside the lock, each with its verdict:
        // an utterance already superseded by a newer speak stays SUPERSEDED
        // (no fallback), only the newest returns RELEASED.
        for (task in skipped) task.settleWhenSkipped?.invoke()
    }

    companion object {
        /** Priority slots for the foreground-first worker. */
        const val PRIORITY_FOREGROUND = 0
        const val PRIORITY_PREFILL = 1

        /** Spec default: int8 Supertonic runs 5 diffusion steps; fewer garble (device sweep). */
        const val NUM_STEPS = 5

        /**
         * Fixed confirmation lines the intent tables speak without a variable
         * value; prefilled after a load so the common lines start at once.
         * (Client-owned error lines; extended as intent tables land.)
         */
        val PREFILL_PHRASES = listOf(
            "Paused.",
            "Resumed.",
            "Done.",
            "Skipped.",
        )

        /** Producer-id base for playback-buffer reference admissions (distinct from the platform TTS). */
        const val PRODUCER_BASE = 0x105000L

        const val REFERENCE_RATE_HZ = 16_000
    }
}

/** Linear resampler with absolute source positions (no per-slice phase drift). */
internal fun resampleFloat(samples: FloatArray, fromInclusive: Int, toExclusive: Int, fromRate: Int, toRate: Int): FloatArray {
    if (fromRate == toRate) return samples.copyOfRange(fromInclusive, toExclusive)
    val count = toExclusive - fromInclusive
    if (count <= 0) return FloatArray(0)
    val startOut = (fromInclusive.toLong() * toRate / fromRate).toInt()
    val endOut = (toExclusive.toLong() * toRate / fromRate).toInt()
    val out = FloatArray((endOut - startOut).coerceAtLeast(0))
    val step = fromRate.toDouble() / toRate
    for (i in out.indices) {
        val pos = startOut.toDouble() * step + i * step - fromInclusive
        val i0 = pos.toInt().coerceIn(0, count - 1)
        val i1 = (i0 + 1).coerceAtMost(count - 1)
        val frac = pos - i0.coerceAtMost(pos.toInt())
        out[i] = samples[fromInclusive + i0] * (1 - frac).toFloat() + samples[fromInclusive + i1] * frac.toFloat()
    }
    return out
}

/** Outcome of one local utterance, so the router can honor the no-fallback-on-supersession rule. */
enum class LocalSpeakOutcome {
    PLAYED,

    /** A newer utterance replaced this one; no system-voice fallback. */
    SUPERSEDED,
    FAILED,

    /** The engine was released; the router falls back to the system voice. */
    RELEASED,
}

/**
 * The routing seam for the local engine: lets `RoutingTtsEngine` treat a
 * superseded utterance differently from a failure without exposing the whole
 * concrete engine.
 */
interface SupersessionAwareLocalTts : TtsEngine {
    suspend fun speakOrSuperseded(text: String, language: String): LocalSpeakOutcome
    fun prefill(texts: List<String>, language: String)

    // interrupt() comes from TtsEngine; it stays part of
    // this contract because supersession must reach in-flight audio.
}


/** Where runUtterance's post-generation critical section lands (see [LocalVoiceTtsEngine]). */
private sealed interface GenerationDecision {
    data class Outcome(val outcome: LocalSpeakOutcome) : GenerationDecision
    data object Cancelled : GenerationDecision
    data object Proceed : GenerationDecision
}
