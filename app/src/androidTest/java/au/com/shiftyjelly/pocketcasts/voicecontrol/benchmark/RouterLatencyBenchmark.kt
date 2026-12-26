package au.com.shiftyjelly.pocketcasts.voicecontrol.benchmark

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.LfmPrompt
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.SlotExtractor
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.lfm.LfmLabel
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.lfm.LfmNative
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.lfm.LfmTokenSpan
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Router end-to-end latency on device (Task 6 measurement): prompt render, tokenize,
 * classify, and the branch (extract from the transcript). >=100 requests, p50/p95
 * printed to stdout (visible in the connected-check XML).
 */
@RunWith(AndroidJUnit4::class)
class RouterLatencyBenchmark {

    @Test
    fun routerLatencyAfter() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.filesDir, "function-call")
        assertTrue(
            "LFM model not present in filesDir",
            LfmNative.load(
                modelPath = File(dir, "model.gguf").path,
                classifierPath = File(dir, "classifier.bin").path,
                labelMapPath = File(dir, "label_map.json").path,
            ),
        )
        val utterances = listOf(
            "skip back thirty seconds",
            "skip forward two minutes",
            "rewind fifteen seconds",
            "pause playback",
            "play The Daily",
            "set a sleep timer for thirty minutes",
            "jump to the fifth chapter",
            "set the volume to forty percent",
            "speed up playback",
            "go back a minute",
        )
        val warmups = 10
        val requests = 120
        val totalMs = mutableListOf<Long>()
        repeat(warmups + requests) { i ->
            val utterance = utterances[i % utterances.size]
            val start = android.os.SystemClock.elapsedRealtime()
            val prompt = LfmPrompt.render(transcript = utterance)
            val promptIds = LfmNative.tokenize(prompt) ?: error("tokenize failed")
            val userIds = LfmNative.tokenize(utterance) ?: error("tokenize failed")
            val span = LfmTokenSpan.lastUserTokenSpan(promptIds, userIds)
            val label = LfmNative.classify(promptIds, span.first, span.second)
                ?: error("classify failed")
            if (!label.isNullOrEmpty() && label != "no_match") {
                val (tool, action) = LfmLabel.parse(label)
                if (tool != "no_match") {
                    SlotExtractor.extract(tool, action, utterance)
                }
            }
            if (i >= warmups) totalMs.add(android.os.SystemClock.elapsedRealtime() - start)
            // The router resets the native context between turns; benchmark the same way.
            LfmNative.reset()
        }
        println("ROUTER_LATENCY after n=${totalMs.size} p50=${percentile(totalMs, 50)}ms p95=${percentile(totalMs, 95)}ms mean=${totalMs.average()}ms max=${totalMs.max()}ms")
        LfmNative.release()
    }

    private fun percentile(values: List<Long>, p: Int): Long {
        val sorted = values.sorted()
        val index = ((p / 100.0) * (sorted.size - 1)).toInt()
        return sorted[index]
    }
}
