package au.com.shiftyjelly.pocketcasts.voicecontrol.benchmark

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackend
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.CanaryFlashBackend
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.SenseVoiceBackend
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.VoiceLanguage
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.NativeVad
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.JniWakeWordNative
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.OpenWakeWordDetector
import java.io.File
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Sherpa-onnx binary parity harness (before/after a runtime upgrade).
 *
 * Staged by the driver into filesDir/sherpa_parity/: parity_manifest.json plus
 * the clips it lists. Per clip it records the production wake detector's score
 * and decision, the native Silero VAD speech probabilities, and the ASR
 * transcripts and decode times through the real sherpa JNI recognizers, then
 * writes parity-result-<label>.json back into the staged directory. The
 * upgrade is sound when every recorded value is identical (wake/VAD/ASR text)
 * or within run noise (timings) across the two binaries and three runs.
 */
@RunWith(AndroidJUnit4::class)
class SherpaParityBenchmark {

    private lateinit var context: Context
    private lateinit var benchDir: File
    private lateinit var runLabel: String

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        benchDir = File(context.filesDir, "sherpa_parity")
        val manifestFile = File(benchDir, "parity_manifest.json")
        assertTrue("parity manifest not staged by the driver", manifestFile.isFile)
        runLabel =
            InstrumentationRegistry.getArguments()
                .getString("runLabel") ?: "unlabeled"
        assertTrue(
            "wake word detector failed to initialize",
            wakeDetector().isReady,
        )
    }

    @Test
    fun runParity() {
        val manifest = JSONObject(File(benchDir, "parity_manifest.json").readText())
        val clips = manifest.getJSONArray("clips")
        val vad = NativeVad()
        assertTrue("native VAD failed to initialize", vad.init(context.assets))
        // One backend in memory at a time: each Canary config would otherwise
        // duplicate the model and the emulator kills the process (signal 9).
        // Backend results are written into this shared map keyed "<name>|<clipId>".
        val asrResults = mutableMapOf<String, JSONObject>()
        val clipLangs = mutableMapOf<String, String>()
        val clipIds = mutableListOf<String>()
        for (i in 0 until clips.length()) {
            val entry = clips.getJSONObject(i)
            clipIds.add(entry.getString("id"))
            clipLangs[entry.getString("id")] = entry.getString("language")
        }
        // Decode once up front so the sequential backend passes share the cache.
        val decodedCache = mutableMapOf<String, FloatArray>()
        for (i in 0 until clips.length()) {
            val entry = clips.getJSONObject(i)
            val clipFile = File(benchDir, entry.getString("file"))
            require(sha256OfFile(clipFile) == entry.getString("audio_sha256")) {
                "staged clip SHA-256 mismatch: ${entry.getString("id")}"
            }
            decodedCache[entry.getString("id")] = readWavMono16k(clipFile)
        }
        fun record(name: String, backend: AsrBackend) {
            for (id in clipIds) {
                val samples = decodedCache[id] ?: continue
                if (name.startsWith("canary_") && !name.endsWith("_" + clipLangs[id])) continue
                val asrStart = SystemClock.elapsedRealtimeNanos()
                val asr = runBlocking { backend.transcribe(samples, 16000) }
                val asrMs = (SystemClock.elapsedRealtimeNanos() - asrStart) / 1e6
                asrResults["$name|$id"] = JSONObject()
                    .put("${name}_ms", asrMs)
                    .put("${name}_text", asr.text)
                    .put("${name}_lang", asr.detectedLanguage ?: "")
            }
        }
        runBlocking {
            SenseVoiceBackend().also {
                it.setModelDir(downloadModelFiles(it))
                it.ensureReady().getOrThrow()
            }
                .let {
                    record("sensevoice", it)
                    it.release()
                }
        }
        runBlocking {
            CanaryFlashBackend(
                VoiceLanguage(currentLocale = { Locale.getDefault() }, languageOverride = { "" }),
            )
                .also {
                    it.setModelDir(downloadModelFiles(it))
                    it.ensureReady().getOrThrow()
                }
                .let {
                    record("canary", it)
                    it.release()
                }
        }
        val tagByLang = mapOf("de" to "de-DE", "es" to "es-ES", "fr" to "fr-FR")
        for (localeTag in listOf("de", "es", "fr")) {
            runBlocking {
                CanaryFlashBackend(
                    VoiceLanguage(
                        currentLocale = { Locale.forLanguageTag(tagByLang.getValue(localeTag)) },
                        languageOverride = { "" },
                    ),
                )
                    .also {
                        it.setModelDir(downloadModelFiles(it))
                        it.ensureReady().getOrThrow()
                    }
                    .let {
                        record("canary_$localeTag", it)
                        it.release()
                    }
            }
        }

        val results = JSONArray()
        for (i in 0 until clips.length()) {
            val entry = clips.getJSONObject(i)
            val id = entry.getString("id")
            val clipFile = File(benchDir, entry.getString("file"))
            require(sha256OfFile(clipFile) == entry.getString("audio_sha256")) {
                "staged clip SHA-256 mismatch: $id"
            }
            val samples = readWavMono16k(clipFile)
            val result = JSONObject().put("id", id)

            val wakeStart = SystemClock.elapsedRealtimeNanos()
            val detection = runBlocking {
                wakeDetector().detect(
                    samples,
                    sampleRateHz = 16000,
                    speechOnsetSample = 0,
                )
            }
            result
                .put(
                    "wake_ms",
                    (SystemClock.elapsedRealtimeNanos() - wakeStart) / 1e6,
                )
                .put("wake_detected", detection.detected)
                .put("wake_score", detection.confidence.toDouble())

            val probs = JSONArray()
            val vadPcm = ShortArray(samples.size)
            for (j in samples.indices) {
                vadPcm[j] = (samples[j] * Short.MAX_VALUE)
                    .toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    .toShort()
            }
            // Production prediction sequence (NativeVadProcessor.cpp, unchanged by
            // this upgrade), reproduced on the same Silero session: frame 1024,
            // RMS gate 200 skips Silero entirely below it (prob forced 0), speech
            // = prob >= 0.2, segment finalized after 7 consecutive gated-silent
            // frames with a 20-frame pre-roll onset. These are harness spans
            // derived from the production-gated sequence, not the C++ thread's
            // own output.
            var vadStart = SystemClock.elapsedRealtimeNanos()
            val segments = JSONArray()
            var frame = 0
            var inSpeech = false
            var silenceRun = 0
            var firstSpeechFrame = -1
            var lastSpeechFrame = -1
            while ((frame + 1) * VAD_CHUNK <= vadPcm.size) {
                val chunk = vadPcm.copyOfRange(frame * VAD_CHUNK, (frame + 1) * VAD_CHUNK)
                var rms = 0.0
                for (s in chunk) rms += s.toDouble() * s
                rms = kotlin.math.sqrt(rms / VAD_CHUNK)
                // Production gates only the prediction: a gated-out frame still
                // counts toward the seven-frame silence timeout below.
                val prob = if (rms >= VAD_RMS_THRESHOLD) {
                    vad.speechProbability(chunk).toDouble()
                } else {
                    probs.put(0.0)
                    if (inSpeech) {
                        silenceRun++
                        if (silenceRun >= VAD_SILENCE_TIMEOUT_FRAMES) {
                            val onset = maxOf(0, firstSpeechFrame - VAD_CONTEXT_FRAMES) * VAD_CHUNK
                            segments.put(JSONArray().put(onset).put((lastSpeechFrame + 1) * VAD_CHUNK))
                            inSpeech = false
                        }
                    }
                    frame++
                    continue
                }
                probs.put(prob)
                if (prob >= VAD_SPEECH_THRESHOLD) {
                    if (!inSpeech) {
                        inSpeech = true
                        firstSpeechFrame = frame
                    }
                    silenceRun = 0
                    lastSpeechFrame = frame
                } else if (inSpeech) {
                    silenceRun++
                    if (silenceRun >= VAD_SILENCE_TIMEOUT_FRAMES) {
                        val onset = maxOf(0, firstSpeechFrame - VAD_CONTEXT_FRAMES) * VAD_CHUNK
                        segments.put(JSONArray().put(onset).put((lastSpeechFrame + 1) * VAD_CHUNK))
                        inSpeech = false
                    }
                }
                frame++
            }
            if (inSpeech) {
                val onset = maxOf(0, firstSpeechFrame - VAD_CONTEXT_FRAMES) * VAD_CHUNK
                segments.put(JSONArray().put(onset).put((lastSpeechFrame + 1) * VAD_CHUNK))
            }
            result
                .put("vad_ms", (SystemClock.elapsedRealtimeNanos() - vadStart) / 1e6)
                .put("vad_probs", probs)
                .put("vad_segments", segments)

            // attach the sequentially-computed ASR results for this clip
            for ((key, obj) in asrResults.entries) {
                val parts = key.split("|")
                if (parts.size == 2 && parts[1] == id) {
                    for (k in obj.keys()) result.put(k, obj.get(k))
                }
            }
            results.put(result)
        }

        val output = JSONObject()
            .put("version", 1)
            .put("run_label", runLabel)
            .put(
                "device",
                JSONObject()
                    .put("model", Build.MODEL)
                    .put("os_version", Build.VERSION.SDK_INT)
                    .put("abis", JSONArray(Build.SUPPORTED_ABIS.toList())),
            )
            .put("results", results)
        File(benchDir, "parity-result-$runLabel.json").writeText(output.toString())
        Log.i(TAG, "Wrote ${results.length()} parity results ($runLabel)")
    }

    private fun wakeDetector(): OpenWakeWordDetector = OpenWakeWordDetector(context, JniWakeWordNative())

    /** Downloads each pinned model file unless a verified copy is already staged. */
    private fun downloadModelFiles(backend: AsrBackend): File {
        val spec = backend.requiredModel
        val dir = File(context.filesDir, spec.targetDir)
        dir.mkdirs()
        for (file in spec.files) {
            val target = File(dir, file.filename)
            if (target.isFile && sha256OfFile(target) == file.sha256) continue
            val bytes = URL(file.url).readBytes()
            require(sha256(bytes) == file.sha256) {
                "downloaded model content mismatch: ${file.filename}"
            }
            target.writeBytes(bytes)
        }
        return dir
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private fun sha256OfFile(file: File): String = sha256(file.readBytes())

    /** Minimal RIFF/WAVE reader: 16-bit PCM mono 16 kHz, as float samples in [-1, 1]. */
    private fun readWavMono16k(file: File): FloatArray {
        val bytes = file.readBytes()
        require(bytes.size > 44 && String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WAVE") {
            "not a RIFF/WAVE file: $file"
        }
        var pos = 12
        var audioFormat = -1
        var channels = -1
        var bitsPerSample = -1
        var sampleRate = -1
        var dataStart = -1
        var dataLen = 0
        while (pos + 8 <= bytes.size) {
            val chunkId = String(bytes, pos, 4)
            val chunkLen = java.lang.Integer.reverseBytes(
                java.nio.ByteBuffer.wrap(bytes, pos + 4, 4).int,
            )
            if (chunkId == "fmt ") {
                val fmt = java.nio.ByteBuffer.wrap(bytes, pos + 8, chunkLen)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                audioFormat = fmt.short.toInt()
                channels = fmt.short.toInt()
                sampleRate = fmt.int
                fmt.position(fmt.position() + 4) // byte rate
                fmt.position(fmt.position() + 2) // block align
                bitsPerSample = fmt.short.toInt()
            } else if (chunkId == "data") {
                dataStart = pos + 8
                dataLen = chunkLen
                break
            }
            pos += 8 + chunkLen + (chunkLen and 1)
        }
        require(dataStart > 0) { "no data chunk: $file" }
        require(audioFormat == 1 && channels == 1 && bitsPerSample == 16 && sampleRate == 16000) {
            "expected 16 kHz mono PCM16: format=$audioFormat channels=$channels bits=$bitsPerSample rate=$sampleRate: $file"
        }
        val bb = java.nio.ByteBuffer.wrap(bytes, dataStart, dataLen)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val count = dataLen / 2
        val out = FloatArray(count)
        for (i in 0 until count) out[i] = bb.short / 32768.0f
        return out
    }

    private companion object {
        const val TAG = "SherpaParity"
        const val VAD_CHUNK = 1024
        const val VAD_SPEECH_THRESHOLD = 0.2
        const val VAD_RMS_THRESHOLD = 200.0
        const val VAD_SILENCE_TIMEOUT_FRAMES = 7
        const val VAD_CONTEXT_FRAMES = 20
    }
}
