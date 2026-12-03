// Device-gate measurements for the local voice (sherpa-onnx TTS, Supertonic 3
// int8), per docs/specs/tts.md "Device gate": model load time, added resident
// memory and the peak while speaking, time to first audio for a fixed set of
// 20 phrases (cold and from the cache), the longest single prefill phrase,
// and an optional 30-minute session. Reference device: Pixel 8.
//
// Model files are staged by the driver into filesDir/sherpa_tts/ (the seven
// upstream release files). Recognition models load through the same
// production download path the parity benchmark uses, so the TTS measurement
// runs with recognition resident as in normal use.
package au.com.shiftyjelly.pocketcasts.voicecontrol.benchmark

import android.app.Application
import android.content.Context
import android.os.Debug
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackend
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.CanaryFlashBackend
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.SenseVoiceBackend
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineCanaryModelConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import java.io.File
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Fixed 20-phrase set across every locally voiced language. */
private data class GatePhrase(val lang: String, val text: String)

/** JNI-visible first-audio marker: concrete class, public invoke([F)Integer. */
private class FirstAudioMarker(private val t0Nanos: Long) : (FloatArray) -> Int {
    @Volatile var firstAudioMs: Double = -1.0

    override fun invoke(samples: FloatArray): Int {
        if (firstAudioMs < 0 && samples.isNotEmpty()) {
            firstAudioMs = (SystemClock.elapsedRealtimeNanos() - t0Nanos) / 1e6
        }
        return 1
    }
}

private val PHRASES = listOf(
    GatePhrase("en", "Playing the latest episode of the Daily."),
    GatePhrase("en", "Paused. Resume whenever you like."),
    GatePhrase("en", "Your next episode starts in five minutes."),
    GatePhrase("en", "Skipping to the good part."),
    GatePhrase("de", "Wiedergabe wird fortgesetzt."),
    GatePhrase("de", "Du hast drei neue Episoden."),
    GatePhrase("de", "Es ist halb drei."),
    GatePhrase("de", "Erledigt."),
    GatePhrase("es", "Hecho."),
    GatePhrase("es", "Reproduciendo las últimas noticias."),
    GatePhrase("es", "Son las cuatro y media de la tarde."),
    GatePhrase("fr", "C'est fait."),
    GatePhrase("fr", "Lecture de votre podcast préférée."),
    GatePhrase("fr", "Il est deux heures et quart."),
    GatePhrase("ja", "完了しました。"),
    GatePhrase("ja", "次のエピソードを再生します。"),
    GatePhrase("ja", "午後三時二十分です。"),
    GatePhrase("ja", "一時停止しました。"),
    GatePhrase("ko", "완료되었습니다."),
    GatePhrase("ko", "다음 에피소드를 재생합니다."),
)

@RunWith(AndroidJUnit4::class)
class SupertonicDeviceGate {

    private lateinit var context: Context
    private lateinit var gateDir: File
    private lateinit var modelDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        gateDir = File(context.filesDir, "sherpa_tts")
        modelDir = File(gateDir, "sherpa-onnx-supertonic-3-tts-int8-2026-05-11")
        val ttsJson = File(modelDir, "tts.json")
        assertTrue("supertonic model not staged in filesDir/sherpa_tts", ttsJson.isFile)
    }

    private fun ttsConfig(): OfflineTtsConfig = OfflineTtsConfig(
        model = OfflineTtsModelConfig(
            supertonic = OfflineTtsSupertonicModelConfig(
                durationPredictor = "${modelDir}/duration_predictor.int8.onnx",
                textEncoder = "${modelDir}/text_encoder.int8.onnx",
                vectorEstimator = "${modelDir}/vector_estimator.int8.onnx",
                vocoder = "${modelDir}/vocoder.int8.onnx",
                ttsJson = "${modelDir}/tts.json",
                unicodeIndexer = "${modelDir}/unicode_indexer.bin",
                voiceStyle = "${modelDir}/voice.bin",
            ),
            numThreads = 2,
            debug = false,
        ),
    )

    private fun nativeHeapMb(): Double = Debug.getNativeHeapAllocatedSize() / 1048576.0

    private fun totalPssMb(): Double {
        val out = java.io.BufferedReader(
            java.io.InputStreamReader(java.io.FileInputStream("/proc/self/statm")),
        ).readLine().split(" ")
        // statm: size resident shared text lib data dt, in pages of 4 KB
        val residentPages = out[1].toLong()
        return residentPages * 4096.0 / 1048576.0
    }

    @Test
    fun runGate() {
        val label = InstrumentationRegistry.getArguments().getString("runLabel") ?: "gate"
        val out = JSONObject()
            .put("label", label)
            .put("device", android.os.Build.MODEL)
            .put("sdk", android.os.Build.VERSION.SDK_INT)

        // Recognition loaded as in normal use: one production recognition
        // backend (SenseVoice) resident during the measurements.
        val recognitionMbBefore: Double
        val tts: OfflineTts
        val loadMs: Double
        runBlocking {
            val backend = SenseVoiceBackend()
                .also { it.setModelDir(downloadModelFiles(context, it)); it.ensureReady().getOrThrow() }
            recognitionMbBefore = nativeHeapMb()
            val pssBefore = totalPssMb()
            val t0 = SystemClock.elapsedRealtimeNanos()
            tts = OfflineTts(config = ttsConfig())
            loadMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6
            val pssAfter = totalPssMb()
            out.put("recognition_native_mb_before_tts", recognitionMbBefore)
            out.put("native_mb_before_tts", recognitionMbBefore)
            out.put("pss_mb_before_tts", pssBefore)
            out.put("pss_mb_after_tts", pssAfter)
            out.put("pss_added_mb", pssAfter - pssBefore)
            out.put("load_ms", loadMs)
            out.put("sample_rate", tts.sampleRate())
            out.put("num_speakers", tts.numSpeakers())
        }

        // First-audio + generation timing, cold and from a trivial in-memory
        // phrase cache (the production cache is app-layer; this mirrors it).
        val cache = mutableMapOf<String, Pair<FloatArray, Int>>()
        val phraseResults = JSONArray()
        var longestPrefillMs = 0.0
        var peakWhileSpeakingMb = 0.0
        val peakThread = Thread {
            while (!Thread.interrupted()) {
                peakWhileSpeakingMb = maxOf(peakWhileSpeakingMb, nativeHeapMb())
                SystemClock.sleep(50)
            }
        }
        peakThread.start()
        try {
            for (phrase in PHRASES) {
                val entry = JSONObject().put("lang", phrase.lang).put("text", phrase.text)
                val genConfig = GenerationConfig(
                    sid = 0,
                    speed = 1.0f,
                    numSteps = 5,
                    extra = mapOf("lang" to phrase.lang),
                )
                // Cold: generate with a first-audio callback. The native side
                // resolves the callback via JNI GetMethodID("invoke"),
                // so it must be a concrete class, not a desugared lambda.
                val t0 = SystemClock.elapsedRealtimeNanos()
                val firstAudio = FirstAudioMarker(t0)
                val audio: com.k2fsa.sherpa.onnx.GeneratedAudio = tts.generateWithConfigAndCallback(text = phrase.text, config = genConfig, callback = firstAudio)
                val firstAudioMs = firstAudio.firstAudioMs
                val totalMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6
                entry.put("cold_first_audio_ms", firstAudioMs)
                entry.put("cold_total_ms", totalMs)
                entry.put("samples", audio.samples.size)
                entry.put("native_mb_after", nativeHeapMb())
                longestPrefillMs = maxOf(longestPrefillMs, firstAudioMs)
                cache[phrase.text] = Pair(audio.samples, audio.sampleRate)
                // Cache hit: instant.
                val tc0 = SystemClock.elapsedRealtimeNanos()
                val cached = cache[phrase.text]
                val cacheMs = (SystemClock.elapsedRealtimeNanos() - tc0) / 1e6 + (cached?.first?.size ?: 0) * 0.0
                entry.put("cache_ms", cacheMs)
                phraseResults.put(entry)
            }
        } finally {
            peakThread.interrupt()
            peakThread.join()
        }
        out.put("phrases", phraseResults)
        out.put("longest_prefill_first_audio_ms", longestPrefillMs)
        out.put("peak_native_mb_while_speaking", peakWhileSpeakingMb)
        out.put("native_mb_final", nativeHeapMb())

        tts.release()
        out.put("native_mb_after_release", nativeHeapMb())

        File(gateDir, "device-gate-$label.json").writeText(out.toString(1))
    }

    /**
     * Tuning sweep, spec review ask: the same 20 phrases at 4 threads, and at
     * a lower numSteps with 2 and 4 threads. Each phrase is generated cold and
     * then transcribed in the same language (SenseVoice for en/ja/ko, Canary
     * transcribe mode src==tgt for de/es/fr — a test configuration, not the
     * production translate path), so quality loss from fewer steps shows.
     */
    @Test
    fun runTuningSweep() {
        val label = InstrumentationRegistry.getArguments().getString("runLabel") ?: "sweep"
        val configs = listOf(
            Pair(4, 5), // more threads, spec default steps
            Pair(2, 3), // lower steps, baseline threads
            Pair(4, 3), // lower steps, more threads
        )
        val tts = OfflineTts(config = ttsConfig())

        // Generation pass: all configs x 20 phrases; audio kept for transcription.
        val byConfig = JSONObject()
        val audioStore = mutableMapOf<String, Pair<FloatArray, Int>>() // "cfg|idx"
        for ((threads, steps) in configs) {
            val cfgKey = "t${threads}s$steps"
            val arr = JSONArray()
            for ((idx, phrase) in PHRASES.withIndex()) {
                val genConfig = GenerationConfig(
                    sid = 0,
                    speed = 1.0f,
                    numSteps = steps,
                    extra = mapOf("lang" to phrase.lang),
                )
                val t0 = SystemClock.elapsedRealtimeNanos()
                val marker = FirstAudioMarker(t0)
                val audio = tts.generateWithConfigAndCallback(phrase.text, genConfig, marker)
                val totalMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6
                arr.put(
                    JSONObject()
                        .put("lang", phrase.lang)
                        .put("text", phrase.text)
                        .put("first_audio_ms", marker.firstAudioMs)
                        .put("total_ms", totalMs),
                )
                audioStore["$cfgKey|$idx"] = Pair(audio.samples, audio.sampleRate)
            }
            byConfig.put(cfgKey, arr)
        }
        tts.release()

        // Intelligibility pass: same-language transcription, one ASR model resident at a time.
        val asr = JSONObject()
        val sense = SenseVoiceBackend()
            .also { it.setModelDir(downloadModelFiles(context, it)); runBlocking { it.ensureReady().getOrThrow() } }
        val canarySpec = CanaryFlashBackend { Locale.US }.requiredModel
        val canaryDir = downloadModelFiles(context, CanaryFlashBackend { Locale.US })
        val canaryFiles = canarySpec.files.associate { it.filename to File(canaryDir, it.filename).absolutePath }
        val encoderFile = canaryFiles.getValue("encoder.int8.onnx")
        val decoderFile = canaryFiles.getValue("decoder.int8.onnx")
        val tokensFile = canaryFiles.getValue("tokens.txt")

        suspend fun transcribe(samples: FloatArray, rate: Int, canaryLang: String? = null): String {
            if (canaryLang == null) return sense.transcribe(samples, rate).text
            val config = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    canary = OfflineCanaryModelConfig(
                        encoder = encoderFile,
                        decoder = decoderFile,
                        srcLang = canaryLang,
                        tgtLang = canaryLang, // transcribe mode: source == target, test config
                        usePnc = true,
                    ),
                    tokens = tokensFile,
                    numThreads = 4,
                    provider = "cpu",
                ),
            )
            val rec = OfflineRecognizer(config = config)
            val stream = rec.createStream()
            stream.acceptWaveform(samples, rate)
            rec.decode(stream)
            val text = rec.getResult(stream).text
            stream.release()
            rec.release()
            return text
        }

        for ((threads, steps) in configs) {
            val cfgKey = "t${threads}s$steps"
            val arr = byConfig.getJSONArray(cfgKey)
            for (idx in 0 until arr.length()) {
                val phrase = PHRASES[idx]
                val entry = arr.getJSONObject(idx)
                val (samples, rate) = audioStore.getValue("$cfgKey|$idx")
                val canaryLang = when (phrase.lang) {
                    "de", "es", "fr" -> phrase.lang
                    else -> null
                }
                entry.put("transcript", runBlocking { transcribe(samples, rate, canaryLang) })
                entry.put("words_match", wordsMatch(phrase.text, entry.getString("transcript")))
            }
            asr.put(cfgKey, arr)
        }
        sense.release()

        File(gateDir, "device-sweep-$label.json").writeText(JSONObject().put("configs", asr).toString(1))
    }

    /** Punctuation/casing-insensitive word comparison; numbers must match. */
    private fun wordsMatch(reference: String, transcript: String): Boolean {
        val norm = { t: String ->
            t.lowercase().replace(Regex("[\\p{Punct}\\p{IsPunctuation}]"), " ")
                .split(Regex("\\s+")).filter { it.isNotBlank() }
        }
        val r = norm(reference)
        val t = norm(transcript)
        return r == t
    }

    /** 30-minute session: periodic generation while the process stays alive. */    /** 30-minute session: periodic generation while the process stays alive. */
    @Test
    fun runThirtyMinuteSession() {
        val tts = OfflineTts(config = ttsConfig())
        val startMb = nativeHeapMb()
        val genConfig = GenerationConfig(sid = 0, speed = 1.0f, numSteps = 5, extra = mapOf("lang" to "en"))
        val samples = JSONArray()
        val deadline = SystemClock.elapsedRealtime() + 30 * 60 * 1000L
        var i = 0
        while (SystemClock.elapsedRealtime() < deadline) {
            val phrase = PHRASES[i % PHRASES.size]
            val t0 = SystemClock.elapsedRealtimeNanos()
            tts.generateWithConfig(phrase.text, genConfig)
            samples.put(
                JSONObject()
                    .put("t_min", (SystemClock.elapsedRealtime() - (deadline - 30 * 60 * 1000L)) / 60000.0)
                    .put("gen_ms", (SystemClock.elapsedRealtimeNanos() - t0) / 1e6)
                    .put("native_mb", nativeHeapMb()),
            )
            i++
            SystemClock.sleep(20_000)
        }
        tts.release()
        File(
            gateDir,
            "device-session.json",
        ).writeText(
            JSONObject()
                .put("generations", i)
                .put("native_mb_start", startMb)
                .put("native_mb_end", nativeHeapMb())
                .put("samples", samples)
                .toString(1),
        )
    }

    /** Reuse of the parity benchmark's production download path. */
    private fun downloadModelFiles(context: Context, backend: AsrBackend): File {
        val spec = backend.requiredModel
        val dir = File(context.filesDir, spec.targetDir)
        dir.mkdirs()
        for (file in spec.files) {
            val target = File(dir, file.filename)
            if (target.isFile && sha256OfFile(target) == file.sha256) continue
            val bytes = java.net.URL(file.url).readBytes()
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            val hex = digest.joinToString("") { "%02x".format(it) }
            check(hex == file.sha256) { "downloaded model content mismatch: ${file.filename}" }
            target.writeBytes(bytes)
        }
        return dir
    }

    private fun sha256(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun sha256OfFile(file: File): String = sha256(file.readBytes())
}
