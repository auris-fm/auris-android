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
import java.util.concurrent.Executors
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext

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

/** Real sink: float PCM through an `AudioTrack` with usage MEDIA (spec arch/android.md). */
class AudioTrackLocalAudioSink(
    @Suppress("unused") private val context: Context,
) : LocalAudioSink {

    private var track: AudioTrack? = null

    @Volatile private var stopRequested = false

    override fun play(
        samples: FloatArray,
        sampleRate: Int,
        stopCheck: () -> Boolean,
        onWritten: (Int) -> Unit,
    ): Int {
        stopRequested = false
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_FLOAT,
        ).coerceAtLeast(sampleRate / 4)
        val t = AudioTrack.Builder()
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
        track = t
        t.play()
        var written = 0
        // Small blocking chunks: each write is bounded, so a stop or a cancelled
        // caller is noticed between chunks instead of inside a full-utterance
        // blocking write.
        val chunk = (sampleRate / 10).coerceAtLeast(256)
        while (written < samples.size && !stopRequested && !stopCheck()) {
            val n = t.write(samples, written, minOf(chunk, samples.size - written), AudioTrack.WRITE_BLOCKING)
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
        // Play is the ONE cleanup owner: stop() from another thread only pauses
        // and flushes; the track is released exactly here, on the playing path.
        runCatching {
            t.pause()
            t.flush()
            t.stop()
        }
        t.release()
        if (track === t) track = null
        return played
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
 * One worker generates audio on a dedicated single-thread dispatcher. Real
 * speech invalidates everything older AT ADMISSION — before it reaches the
 * worker — so an in-flight generation's progress callback stops the native
 * call, an in-flight playback is stopped through the sink, and the new
 * utterance overtakes queued prefill between phrases (one prefill phrase per
 * worker task). Cancellation of the calling job propagates through synthesis
 * (the callback checks the job) and playback (the sink's stop check) and is
 * rethrown, never turned into a system-voice fallback.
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
) : TtsEngine,
    SupersessionAwareLocalTts {

    /** Single-threaded generation+playback worker (spec: dedicated single-thread dispatcher). */
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "local-voice-tts").apply { isDaemon = true } }
    private val workerDispatcher = worker.asCoroutineDispatcher()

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
            worker.execute {
                if (released) return@execute
                generateIntoCache(PrefillJob(text, language))
            }
        }
    }

    private data class PrefillJob(val text: String, val language: String)

    private fun generateIntoCache(job: PrefillJob) {
        val atGeneration = synchronized(lock) { generation }
        val cached = phraseCache.get(modelName, job.text, speakerId)
        if (cached != null) return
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

        LocalSpeakOutcome.FAILED -> false
    }

    /** The three-way outcome the routing layer needs (superseded ≠ failure). */
    override suspend fun speakOrSuperseded(text: String, language: String): LocalSpeakOutcome {
        check(!released) { "Engine is released" }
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
        return withContext(workerDispatcher) {
            val cached = phraseCache.get(modelName, text, speakerId)
            if (cached != null) {
                return@withContext playOrOutcome(cached.samples, cached.sampleRate, myGeneration, myJob)
            }
            val samples = nativeTts.generate(
                text,
                speakerId,
                1.0f,
                NUM_STEPS,
                language,
                callback = { _ ->
                    // Progress callback stops generation once superseded,
                    // released, or the calling job was cancelled.
                    if (synchronized(lock) { generation != myGeneration || released } || myJob?.isCancelled == true) 0 else 1
                },
            )
            val superseded = synchronized(lock) { generation != myGeneration || released }
            if (superseded) return@withContext LocalSpeakOutcome.SUPERSEDED
            if (myJob?.isCancelled == true) throw kotlinx.coroutines.CancellationException("utterance cancelled during generation")
            if (samples.isEmpty()) return@withContext LocalSpeakOutcome.FAILED
            phraseCache.put(modelName, text, speakerId, PhraseCache.Entry(samples, nativeTts.sampleRate))
            playOrOutcome(samples, nativeTts.sampleRate, myGeneration, myJob)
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
                    synchronized(lock) { generation != myGeneration || released } || myJob?.isCancelled == true
                },
                onWritten = { to ->
                    recordReference(samples, recordedTo, to, sampleRate, admission)
                    recordedTo = to
                },
            )
            val superseded = synchronized(lock) { generation != myGeneration || released }
            if (superseded) return LocalSpeakOutcome.SUPERSEDED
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
        synchronized(lock) {
            generation += 1
            released = true
        }
        audioSink.stop()
        // Destroy the native handle on the worker, AFTER whatever generation
        // is in flight has left it: the queued release task runs behind the
        // current task on this single-thread executor.
        worker.execute { nativeTts.release() }
        worker.shutdown()
    }

    companion object {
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
enum class LocalSpeakOutcome { PLAYED, SUPERSEDED, FAILED }

/**
 * The routing seam for the local engine: lets `RoutingTtsEngine` treat a
 * superseded utterance differently from a failure without exposing the whole
 * concrete engine.
 */
interface SupersessionAwareLocalTts : TtsEngine {
    suspend fun speakOrSuperseded(text: String, language: String): LocalSpeakOutcome
    fun prefill(texts: List<String>, language: String)
    fun interrupt()
}
