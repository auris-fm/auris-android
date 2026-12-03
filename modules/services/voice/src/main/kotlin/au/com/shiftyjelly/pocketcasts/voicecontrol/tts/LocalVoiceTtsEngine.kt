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
     * returns 1 to continue, 0 to stop generation early (superseded job).
     * Passing null callback generates without progress checks.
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
 */
interface LocalAudioSink {
    /** Plays [samples] at [sampleRate], blocking until drained. Returns frames actually played. */
    fun play(samples: FloatArray, sampleRate: Int): Int

    /** Stops playback immediately, dropping queued audio. Returns frames played before the stop. */
    fun stop(): Int

    fun release()
}

/** Real sink: float PCM through an `AudioTrack` with usage MEDIA (spec arch/android.md). */
class AudioTrackLocalAudioSink(
    @Suppress("unused") private val context: Context,
) : LocalAudioSink {

    private var track: AudioTrack? = null

    override fun play(samples: FloatArray, sampleRate: Int): Int {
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
        while (written < samples.size) {
            val n = t.write(samples, written, samples.size - written, AudioTrack.WRITE_BLOCKING)
            if (n <= 0) break
            written += n
        }
        // Drain: BLOCKING writes above queue everything; wait for playback to finish.
        t.waitForPlayoutCompleteOrStop()
        val played = t.playbackHeadPosition
        t.stop()
        t.release()
        if (track === t) track = null
        return played
    }

    private fun AudioTrack.waitForPlayoutCompleteOrStop() {
        val target = playbackHeadPosition.coerceAtLeast(0)
        // The blocking writes queue all frames; poll until the head reaches the queued
        // length or the track is stopped from another thread.
        while (track != null && this === track && playbackHeadPosition < target && playbackHeadPosition >= 0) {
            SystemClock.sleep(20)
        }
    }

    override fun stop(): Int {
        val t = track ?: return 0
        val played = t.playbackHeadPosition
        t.pause()
        t.flush()
        t.stop()
        t.release()
        track = null
        return played
    }

    override fun release() {
        stop()
    }
}

/**
 * The local voice engine (spec tts.md; arch/android.md §Local voice).
 *
 * One worker generates audio on a dedicated single-thread dispatcher, one
 * phrase per job; a `speak()` job always goes ahead of queued prefill jobs.
 * Where the native generation accepts a progress callback, the callback stops
 * generation once the job is superseded; a superseded job's audio is discarded
 * before playback and never falls back to the system voice.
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
) : TtsEngine,
    SupersessionAwareLocalTts {

    /** Single-threaded generation+playback worker (spec: dedicated single-thread dispatcher). */
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "local-voice-tts").apply { isDaemon = true } }
    private val workerDispatcher = worker.asCoroutineDispatcher()

    private val lock = Any()

    /** Generation counter: a newer speak() supersedes everything older. */
    @Volatile private var generation = 0

    @Volatile private var released = false

    /** Prefill jobs queued behind real speech (monotonic order). */
    private val prefillQueue = ArrayDeque<PrefillJob>()

    override suspend fun warmUp(language: String) {
        // The engine object is loaded by the routing layer before this engine is
        // constructed, so warm-up only needs to prefill fixed lines.
        prefill(PREFILL_PHRASES, language)
    }

    /**
     * Queues [texts] for background generation into the phrase cache. A real
     * `speak()` always goes ahead of these.
     */
    override fun prefill(texts: List<String>, language: String) {
        if (released) return
        synchronized(lock) {
            for (text in texts) prefillQueue.addLast(PrefillJob(text, language))
        }
        // Kick the worker with a generation run that drains prefill first.
        worker.execute { drainPrefill() }
    }

    private data class PrefillJob(val text: String, val language: String)

    private fun drainPrefill() {
        while (true) {
            val job = synchronized(lock) {
                if (released) return
                prefillQueue.removeFirstOrNull()
            } ?: return
            val current = synchronized(lock) { generation }
            generateIntoCache(job, current)
        }
    }

    private fun generateIntoCache(job: PrefillJob, atGeneration: Int) {
        val key = cacheLanguage(job.language)
        val cached = phraseCache.get(modelName, job.text, key, speakerId)
        if (cached != null) return
        val samples = nativeTts.generate(job.text, speakerId, 1.0f, NUM_STEPS, key, null)
        synchronized(lock) {
            // A superseded prefill is discarded.
            if (released || generation != atGeneration) return
            if (samples.isNotEmpty()) {
                phraseCache.put(modelName, job.text, key, speakerId, PhraseCache.Entry(samples, nativeTts.sampleRate))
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
        return withContext(workerDispatcher) {
            val myGeneration = synchronized(lock) {
                generation += 1
                generation
            }
            // A real speak() invalidates queued prefill jobs' usefulness order:
            // they still run later, but never before this utterance.
            val cacheLang = cacheLanguage(language)
            val cached = phraseCache.get(modelName, text, cacheLang, speakerId)
            if (cached != null) {
                return@withContext playOrOutcome(cached.samples, cached.sampleRate, myGeneration)
            }
            val samples = nativeTts.generate(
                text,
                speakerId,
                1.0f,
                NUM_STEPS,
                language,
                callback = { _ ->
                    // Progress callback stops generation once superseded.
                    if (synchronized(lock) { generation != myGeneration || released }) 0 else 1
                },
            )
            val superseded = synchronized(lock) { generation != myGeneration || released }
            if (superseded) return@withContext LocalSpeakOutcome.SUPERSEDED
            if (samples.isEmpty()) return@withContext LocalSpeakOutcome.FAILED
            phraseCache.put(modelName, text, cacheLang, speakerId, PhraseCache.Entry(samples, nativeTts.sampleRate))
            if (play(samples, nativeTts.sampleRate, myGeneration)) LocalSpeakOutcome.PLAYED else LocalSpeakOutcome.SUPERSEDED
        }
    }

    private fun playOrOutcome(samples: FloatArray, sampleRate: Int, myGeneration: Int): LocalSpeakOutcome = if (play(samples, sampleRate, myGeneration)) LocalSpeakOutcome.PLAYED else LocalSpeakOutcome.SUPERSEDED

    /** Plays [samples]; returns true when fully played, false when superseded/stopped. */
    private fun play(samples: FloatArray, sampleRate: Int, myGeneration: Int): Boolean {
        val played = audioSink.play(samples, sampleRate)
        val superseded = synchronized(lock) { generation != myGeneration || released }
        if (superseded) return false
        if (played < samples.size) {
            throw TtsPlaybackIncompleteException(
                framesWritten = samples.size,
                framesPlayed = played,
            )
        }
        return true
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
            prefillQueue.clear()
        }
        audioSink.stop()
        nativeTts.release()
        worker.shutdown()
    }

    /** Cache keys and the native `lang` extra both use the primary subtag. */
    private fun cacheLanguage(language: String): String = TtsVoiceMapping.primarySubtag(language)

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
    }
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
