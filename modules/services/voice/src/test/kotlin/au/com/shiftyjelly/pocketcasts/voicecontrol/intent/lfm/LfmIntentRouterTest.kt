package au.com.shiftyjelly.pocketcasts.voicecontrol.intent.lfm

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.utils.log.LogBuffer
import au.com.shiftyjelly.pocketcasts.voicecontrol.dialog.VoiceDialogManager
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.ToolCall
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.ToolCallMapper
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent
import au.com.shiftyjelly.pocketcasts.voicecontrol.mode.ListeningMode
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.IntentRoutingInput
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelManager
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.RouterInputFormat
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.TranslationKind
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognitionContext
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.MicExposure
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LfmIntentRouterTest {

    private val admittedId = "6f9619ff-8b86-d011-b42d-00c04fc964ff"

    @get:Rule val tempDir = TemporaryFolder()

    @Test
    fun diagnostics_carryTheAdmittedUtteranceIdentity() = runTest {
        // Spec 3b1def9: the routing diagnostic records THE admitted utterance UUID, not a second ID
        // minted at the routing boundary. The exported VoiceRouter record must pair with the turn by
        // identity, so the value is an input to recognize(), never generated here.
        val inference = FakeLfmInference().apply {
            classifyLabel = "no_match:"
        }
        val diagnostics = mutableListOf<RouterStageDiagnostic>()
        val router = createRouter(inference).also { it.diagnosticSink = { diagnostics += it } }
        val admitted = "6f9619ff-8b86-d011-b42d-00c04fc964ff"

        router.ensureReady().getOrThrow()
        assertNull(router.recognize(english("hello"), RECOGNITION_CONTEXT, admitted).intent)
        assertEquals(admitted, diagnostics.single().requestId)
    }

    @Test
    fun noMatch_returnsNull() = runTest {
        val inference = FakeLfmInference().apply {
            classifyLabel = "no_match:"
        }
        val diagnostics = mutableListOf<RouterStageDiagnostic>()
        val router = createRouter(inference).also { it.diagnosticSink = { diagnostics += it } }

        router.ensureReady().getOrThrow()
        assertNull(router.recognize(english("hello"), RECOGNITION_CONTEXT, admittedId).intent)
        assertEquals(1, inference.resetCount)
        assertEquals(RouterStageDiagnostic.STAGE_NO_MATCH, diagnostics.single().failedStage)
        assertEquals(RouterInputFormat.EnglishV1.wireName, diagnostics.single().inputFormat)
        assertEquals(TranslationKind.NONE.wireName, diagnostics.single().translationKind)
    }

    @Test
    fun spanFailure_returnsNullWithoutGuessingTool() = runTest {
        val inference = FakeLfmInference().apply {
            tokenizeThrows = IllegalArgumentException("user utterance tokens not found in prompt")
        }
        val diagnostics = mutableListOf<RouterStageDiagnostic>()
        val router = createRouter(inference).also { it.diagnosticSink = { diagnostics += it } }

        router.ensureReady().getOrThrow()
        assertNull(router.recognize(english("pause"), RECOGNITION_CONTEXT, admittedId).intent)
        assertEquals(0, inference.classifyCount)
        assertEquals(RouterStageDiagnostic.STAGE_EXCEPTION, diagnostics.single().failedStage)
        assertEquals(1, inference.resetCount)
    }

    @Test
    fun blankTranscript_emitsBlankStageDiagnostic() = runTest {
        val inference = FakeLfmInference()
        val diagnostics = mutableListOf<RouterStageDiagnostic>()
        val router = createRouter(inference).also { it.diagnosticSink = { diagnostics += it } }

        router.ensureReady().getOrThrow()
        assertNull(router.recognize(english("   "), RECOGNITION_CONTEXT, admittedId).intent)
        assertEquals(RouterStageDiagnostic.STAGE_BLANK, diagnostics.single().failedStage)
        assertEquals(0, inference.resetCount)
    }

    @Test
    fun notReady_emitsNotReadyDiagnostic() = runTest {
        val inference = FakeLfmInference()
        val diagnostics = mutableListOf<RouterStageDiagnostic>()
        val router = createRouter(inference).also { it.diagnosticSink = { diagnostics += it } }

        assertNull(router.recognize(english("pause"), RECOGNITION_CONTEXT, admittedId).intent)
        assertEquals(RouterStageDiagnostic.STAGE_NOT_READY, diagnostics.single().failedStage)
    }

    @Test
    fun ensureReady_failsWhenNativeLoadFails() = runTest {
        val inference = FakeLfmInference().apply {
            loadResult = false
            lastErrorMessage = "invalid classifier.bin magic"
        }
        val router = createRouter(inference)

        assertFalse(router.ensureReady().isSuccess)
    }

    @Test
    fun ensureReady_failsClosedOnUnknownInputFormat() = runTest {
        val inference = FakeLfmInference()
        val router = createRouter(inference, routerInputFormat = "future_v9")

        assertFalse(router.ensureReady().isSuccess)
        val manager = ModelManager(ApplicationProvider.getApplicationContext()).apply {
            filesDir = tempDir.root
        }
        assertFalse(manager.isLfmModelReady())
    }

    @Test
    fun englishV1_promptUsesRouterTranscriptOnly() = runTest {
        val inference = FakeLfmInference().apply {
            classifyLabel = "playback:pause"
        }
        val diagnostics = mutableListOf<RouterStageDiagnostic>()
        val router = createRouter(inference).also { it.diagnosticSink = { diagnostics += it } }

        router.ensureReady().getOrThrow()
        val input = IntentRoutingInput(
            sourceTranscript = "倒回去3分钟。",
            sourceLanguage = "zh",
            routerTranscript = "Go back to 3 minutes.",
            translationKind = TranslationKind.PLATFORM,
        )
        assertEquals(
            VoiceIntent.Playback.Pause,
            router.recognize(input, RECOGNITION_CONTEXT, admittedId).intent,
        )
        assertTrue(inference.tokenizedTexts.any { it == "Go back to 3 minutes." })
        assertFalse(inference.tokenizedTexts.any { it.contains("倒回去") })
        val diagnostic = diagnostics.single()
        assertEquals(RouterStageDiagnostic.OUTCOME_INTENT, diagnostic.finalOutcome)
        assertNull(diagnostic.failedStage)
        assertEquals("zh", diagnostic.sourceLanguage)
        assertEquals(TranslationKind.PLATFORM.wireName, diagnostic.translationKind)
        assertEquals(RouterInputFormat.EnglishV1.wireName, diagnostic.inputFormat)
        assertEquals("playback:pause", diagnostic.classifierLabel)
        assertEquals("q8_0", diagnostic.quant)
    }

    @Test
    fun diagnosticSinkThrows_emitsExactlyOneDiagnosticAndKeepsOutcome() = runTest {
        val inference = FakeLfmInference().apply {
            classifyLabel = "playback:pause"
        }
        val diagnostics = mutableListOf<RouterStageDiagnostic>()
        val router = createRouter(inference).also {
            it.diagnosticSink = { diagnostic ->
                diagnostics += diagnostic
                throw IllegalStateException("sink boom")
            }
        }

        router.ensureReady().getOrThrow()
        assertEquals(
            VoiceIntent.Playback.Pause,
            router.recognize(english("pause"), RECOGNITION_CONTEXT, admittedId).intent,
        )
        assertEquals(1, diagnostics.size)
        assertEquals(RouterStageDiagnostic.OUTCOME_INTENT, diagnostics.single().finalOutcome)
        assertEquals(1, inference.resetCount)
    }

    @Test
    fun resetThrows_preservesRoutingResultAndSingleDiagnostic() = runTest {
        val inference = FakeLfmInference().apply {
            classifyLabel = "playback:pause"
            resetThrows = IllegalStateException("reset boom")
        }
        val diagnostics = mutableListOf<RouterStageDiagnostic>()
        val router = createRouter(inference).also { it.diagnosticSink = { diagnostics += it } }

        router.ensureReady().getOrThrow()
        assertEquals(
            VoiceIntent.Playback.Pause,
            router.recognize(english("pause"), RECOGNITION_CONTEXT, admittedId).intent,
        )
        assertEquals(1, diagnostics.size)
        assertEquals(RouterStageDiagnostic.OUTCOME_INTENT, diagnostics.single().finalOutcome)
        assertEquals(1, inference.resetCount)
    }

    @Test
    fun successPath_recordsDeterministicPerStageAndTotalLatency() = runTest {
        var now = 1_000L
        val inference = FakeLfmInference(onStep = { now += it }).apply {
            classifyLabel = "playback:pause"
        }
        val diagnostics = mutableListOf<RouterStageDiagnostic>()
        val router = createRouter(inference, monoMs = { now }).also {
            it.diagnosticSink = { diagnostics += it }
        }

        router.ensureReady().getOrThrow()
        now = 2_000L
        assertEquals(
            VoiceIntent.Playback.Pause,
            router.recognize(english("pause"), RECOGNITION_CONTEXT, admittedId).intent,
        )
        val diagnostic = diagnostics.single()
        assertEquals(
            mapOf(
                RouterStageDiagnostic.STAGE_TOKENIZE to 20L, // two tokenize calls @10
                RouterStageDiagnostic.STAGE_CLASSIFY to 5L,
                RouterStageDiagnostic.STAGE_EXTRACT to 0L,
                RouterStageDiagnostic.STAGE_MAPPER_DIALOG to 0L,
            ),
            diagnostic.stageLatencyMs,
        )
        assertTrue(diagnostic.stageLatencyMs.keys.all { it in RouterStageDiagnostic.STAGE_LATENCY_KEYS })
        assertEquals(25L, diagnostic.totalLatencyMs)
    }

    @Test
    fun noMatch_recordsOnlyTokenizeAndClassifyLatency() = runTest {
        var now = 100L
        val inference = FakeLfmInference(onStep = { now += it }).apply {
            classifyLabel = "no_match:"
        }
        val diagnostics = mutableListOf<RouterStageDiagnostic>()
        val router = createRouter(inference, monoMs = { now }).also {
            it.diagnosticSink = { diagnostics += it }
        }

        router.ensureReady().getOrThrow()
        now = 500L
        assertNull(router.recognize(english("hello"), RECOGNITION_CONTEXT, admittedId).intent)
        val diagnostic = diagnostics.single()
        assertEquals(
            mapOf(
                RouterStageDiagnostic.STAGE_TOKENIZE to 20L,
                RouterStageDiagnostic.STAGE_CLASSIFY to 5L,
            ),
            diagnostic.stageLatencyMs,
        )
        assertEquals(25L, diagnostic.totalLatencyMs)
    }

    @Test
    fun pauseCommand_mapsToPlaybackPause() = runTest {
        val inference = FakeLfmInference().apply {
            classifyLabel = "playback:pause"
        }
        val router = createRouter(inference)

        router.ensureReady().getOrThrow()
        assertEquals(
            VoiceIntent.Playback.Pause,
            router.recognize(english("pause"), RECOGNITION_CONTEXT, admittedId).intent,
        )
    }

    @Test
    fun seekRelative_mapsDeltaSecondsThroughSlotRepair() = runTest {
        val inference = FakeLfmInference().apply {
            classifyLabel = "playback:seek_relative"
        }
        val router = createRouter(inference)

        router.ensureReady().getOrThrow()
        // Direction is null: the utterance states an amount, and an amount carries its direction
        // in the sign. The separate direction field is for a direction that came *without* one.
        assertEquals(
            VoiceIntent.Playback.SeekRelative(-60),
            router.recognize(english("go back a minute"), RECOGNITION_CONTEXT, admittedId).intent,
        )
    }

    @Test
    fun confidentLocalAction_neverCallsTheSamplerOrDecodeLoop() = runTest {
        // Task 6 red test: classify-then-extract. The router classifies (tool, action) and
        // samples NO token: slot values come from the transcript alone, so generation must run
        // ZERO times on a confident, locally selectable action.
        val inference = FakeLfmInference().apply {
            classifyLabel = "playback:seek_relative"
        }
        val diagnostics = mutableListOf<RouterStageDiagnostic>()
        val router = createRouter(inference).also { it.diagnosticSink = { diagnostics += it } }

        router.ensureReady().getOrThrow()
        assertEquals(
            VoiceIntent.Playback.SeekRelative(-60),
            router.recognize(english("go back a minute"), RECOGNITION_CONTEXT, admittedId).intent,
        )
        assertEquals("exactly one classify, no decode loop", 1, inference.classifyCount)
    }

    @Test
    fun slotValues_comeFromTheTranscriptAlone() = runTest {
        // The frozen-set fact: every slot the product executes comes from the deterministic
        // transcript step; the classified label only names the tool and action.
        val inference = FakeLfmInference().apply {
            classifyLabel = "playback:seek_relative"
        }
        val router = createRouter(inference)

        router.ensureReady().getOrThrow()
        assertEquals(
            "the stated transcript amount wins over anything the decode produced",
            VoiceIntent.Playback.SeekRelative(-60),
            router.recognize(english("go back a minute"), RECOGNITION_CONTEXT, admittedId).intent,
        )
    }

    @Test
    fun slotFailure_defersToCloudNeverNoMatch() = runTest {
        // A stated amount that cannot become a valid slot ("two hours" past the 1 h bound) is a
        // slot FAILURE: the router defers to the cloud with the preserved source transcript.
        // It is never no_match and never a silently defaulted local execution.
        val inference = FakeLfmInference().apply {
            classifyLabel = "playback:seek_relative"
        }
        val router = createRouter(inference)
        val input = IntentRoutingInput(
            sourceTranscript = "rewind two hours",
            sourceLanguage = "en",
            routerTranscript = "rewind two hours",
            translationKind = TranslationKind.NONE,
        )

        router.ensureReady().getOrThrow()
        val intent = router.recognize(input, RECOGNITION_CONTEXT, admittedId).intent
        assertTrue("expected a CloudRoute defer on slot failure, got $intent", intent is VoiceIntent.CloudRoute)
        assertEquals("the defer carries the preserved transcript", "rewind two hours", (intent as VoiceIntent.CloudRoute).request)
        assertEquals(VoiceIntent.CloudRouteOrigin.RoutingFailure, intent.origin)
    }

    @Test
    fun laterPrompts_carryNothingTheRouterProduced() = runTest {
        // Nothing the router generates enters a later prompt or dialog history: the second
        // request's prompt contains the dialog state only, never any tool-call text from the
        // first turn.
        val inference = FakeLfmInference().apply {
            classifyLabel = "playback:seek_relative"
        }
        val router = createRouter(inference)

        router.ensureReady().getOrThrow()
        router.recognize(english("go back a minute"), RECOGNITION_CONTEXT, admittedId)
        router.recognize(english("pause"), RECOGNITION_CONTEXT, admittedId)
        val secondPrompt = inference.tokenizedTexts.last()
        assertFalse(
            "a later prompt must not carry router output",
            secondPrompt.contains("tool_call"),
        )
        assertFalse(secondPrompt.contains("minutes=1"))
    }

    @Test
    fun routingRecord_isWrittenToTheShareableLogBufferWithTranscriptAndOutcome() = runTest {
        val logDir = tempDir.newFolder("logs")
        LogBuffer.setup(logDir.absolutePath)
        val inference = FakeLfmInference().apply { classifyLabel = "no_match:" }
        val router = createRouter(inference)

        router.ensureReady().getOrThrow()
        router.recognize(english("play that thing"), RECOGNITION_CONTEXT, admittedId)

        val line = File(logDir, "debug.log")
            .readLines()
            .single { it.contains("request_id=") }
        assertTrue(line.contains("transcript='play that thing'"))
        assertTrue(line.contains("outcome=${RouterStageDiagnostic.OUTCOME_NO_INTENT}"))
        assertTrue(line.contains("stage=${RouterStageDiagnostic.STAGE_NO_MATCH}"))
        assertTrue(line.contains("reason=${RouterStageDiagnostic.REASON_NO_MATCH}"))
        assertTrue(
            "request_id must be a UUID",
            Regex("request_id=[0-9a-fA-F-]{36}").containsMatchIn(line),
        )
    }

    private fun createRouter(
        inference: FakeLfmInference,
        routerInputFormat: String? = null,
        includeFormatField: Boolean = true,
        monoMs: () -> Long = { System.currentTimeMillis() },
    ): LfmIntentRouter {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = ModelManager(context).apply {
            filesDir = tempDir.root
        }
        seedLfmAssets(
            manager,
            routerInputFormat = routerInputFormat,
            includeFormatField = includeFormatField,
        )
        return LfmIntentRouter(
            dialogManager = VoiceDialogManager(ToolCallMapper()),
            modelManager = manager,
            inference = inference,
            monoMs = monoMs,
        )
    }

    private fun seedLfmAssets(
        manager: ModelManager,
        routerInputFormat: String? = null,
        includeFormatField: Boolean = true,
        quant: String? = "q8_0",
    ) {
        val modelDir = File(manager.filesDir, "function-call").apply { mkdirs() }
        File(modelDir, "model.gguf").writeText("gguf")
        File(modelDir, "classifier.bin").writeText("cls")
        File(modelDir, "label_map.json").writeText("""{"labels":["playback:pause"]}""")
        val formatLine = when {
            !includeFormatField -> ""
            routerInputFormat == null -> """"router_input_format": "english_v1","""
            else -> """"router_input_format": "$routerInputFormat","""
        }
        val quantLine = quant?.let { """"quant": "$it",""" } ?: ""
        File(modelDir, "manifest.json").writeText(
            """
            {
              "version": "2026-06-21-143005",
              $quantLine
              $formatLine
              "assets": {
                "model.gguf": {
                  "bytes": 4,
                  "sha256": "${sha256("gguf")}",
                  "url": "https://example.test/model.gguf"
                },
                "classifier.bin": {
                  "bytes": 3,
                  "sha256": "${sha256("cls")}",
                  "url": "https://example.test/classifier.bin"
                },
                "label_map.json": {
                  "bytes": ${"""{"labels":["playback:pause"]}""".length},
                  "sha256": "${sha256("""{"labels":["playback:pause"]}""")}",
                  "url": "https://example.test/label_map.json"
                }
              }
            }
            """.trimIndent(),
        )
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }

    @Test
    fun outOfPolicyLabel_defersToCloudInsteadOfExecutingLocally() = runTest {
        // A cloud-only label from a stale or mis-trained artifact must never execute locally:
        // the router seam converts it to a cloud defer, preserving the request text.
        val inference = FakeLfmInference().apply {
            classifyLabel = "playback_query:current_podcast"
        }
        val router = createRouter(inference)

        router.ensureReady().getOrThrow()
        val intent = router.recognize(english("what show is this"), RECOGNITION_CONTEXT, admittedId).intent
        assertTrue("expected a CloudRoute defer, got $intent", intent is VoiceIntent.CloudRoute)
        intent as VoiceIntent.CloudRoute
        assertEquals("what show is this", intent.request)
        assertEquals(VoiceIntent.CloudTier.Unknown, intent.tier)
        assertEquals(VoiceIntent.CloudRouteOrigin.RoutingFailure, intent.origin)
    }

    @Test
    fun outOfPolicyLabel_deferPreservesSourceTranscriptNotRoutingTranslation() = runTest {
        // routerTranscript may be the English routing translation; the defer request must
        // carry the immutable source transcript when one exists, never the translation and
        // never a model-authored parameter.
        val inference = FakeLfmInference().apply {
            classifyLabel = "stats_query:not_a_real_action"
        }
        val router = createRouter(inference)
        val input = IntentRoutingInput(
            sourceTranscript = "队列里还有几集",
            sourceLanguage = "zh",
            routerTranscript = "how many episodes are queued",
            translationKind = TranslationKind.BACKEND,
        )

        router.ensureReady().getOrThrow()
        val intent = router.recognize(input, RECOGNITION_CONTEXT, admittedId).intent
        assertTrue("expected a CloudRoute defer, got $intent", intent is VoiceIntent.CloudRoute)
        assertEquals("队列里还有几集", (intent as VoiceIntent.CloudRoute).request)
    }

    @Test
    fun dialogControlLabel_defersToCloudAsOutOfPolicy() = runTest {
        // Contract ruling: dialog_control is internal and excluded from LFM output, so a MODEL
        // label for it is out-of-policy and defers — this replaces the retired expectation that
        // a dialog_control model label routes through the dialog manager. That retirement does
        // NOT move dialog flows to the cloud generally: direct/internal dialog-manager controls
        // are preserved and covered in VoiceDialogManagerTest (direct ToolCall dialog_control:
        // begin/provide/confirm, history retention, completion/clearing), and the router's
        // dialog branch for in-policy labels is unchanged.
        val inference = FakeLfmInference().apply {
            classifyLabel = "dialog_control:begin"
        }
        val router = createRouter(inference)

        router.ensureReady().getOrThrow()
        val intent = router.recognize(english("rename my bookmark"), RECOGNITION_CONTEXT, admittedId).intent
        assertTrue("expected a CloudRoute defer, got $intent", intent is VoiceIntent.CloudRoute)
        assertEquals("rename my bookmark", (intent as VoiceIntent.CloudRoute).request)
    }

    @Test
    fun outOfPolicyLabel_neverReachesGenerationOrLocalExecution() = runTest {
        // Observation, not just outcome: an out-of-policy label must invoke generation ZERO
        // times — generation is the gate to slot repair, mapping, dialog resolution and local
        // execution: classifyCount == 1 proves the label was rejected at the seam before
        // extraction, mapping, dialog resolution and local execution ran.
        val inference = FakeLfmInference().apply {
            classifyLabel = "sleep:end_of_episode"
        }
        val router = createRouter(inference)

        router.ensureReady().getOrThrow()
        val intent = router.recognize(english("pause"), RECOGNITION_CONTEXT, admittedId).intent
        assertTrue("expected a CloudRoute defer, got $intent", intent is VoiceIntent.CloudRoute)
        assertEquals("exactly one classify at the seam, nothing downstream of it", 1, inference.classifyCount)
    }

    @Test
    fun routingPolicy_isExactlyTheTwelveLfmPlusCloudActionsPlusRoute() {
        // The local policy is a CONTRACT surface: exactly the 12 `lfm + cloud` actions plus
        // cloud_route.route. Widening it requires a routing-mark decision, so this is an
        // exact-set assertion, not a containment check.
        val expected = setOf(
            "playback" to "pause",
            "playback" to "resume",
            "playback" to "seek_relative",
            "playback" to "seek_to",
            "playback" to "next_episode",
            "effects" to "set_speed",
            "effects" to "adjust_speed",
            "volume" to "set_volume",
            "volume" to "adjust_volume",
            "sleep" to "set",
            "sleep" to "cancel",
            "bookmark" to "add",
            "cloud_route" to "route",
        )
        assertEquals(expected, LfmRoutingPolicy.locallySelectable)
    }

    @Test
    fun mapper_stillMapsCloudOnlyActionsForCloudSelectedExecution() {
        // The policy gates the LOCAL origin only. The shared mapper stays unrestricted, because
        // cloud-selected execution must be able to run any action the cloud proposes.
        assertEquals(
            VoiceIntent.PlaybackQuery.CurrentPodcast,
            ToolCallMapper().map(ToolCall(name = "playback_query", action = "current_podcast", params = emptyMap())),
        )
    }

    private fun english(transcript: String) = IntentRoutingInput.english(transcript)

    private companion object {
        val RECOGNITION_CONTEXT = VoiceRecognitionContext(
            listeningMode = ListeningMode.Continuous,
            micExposure = MicExposure.Exposed,
        )
    }
}

internal class FakeLfmInference(
    private val onStep: (Long) -> Unit = {},
) : LfmInference {
    var loadResult = true
    var lastErrorMessage = ""
    var classifyLabel: String? = "playback:pause"
    var tokenizeThrows: Throwable? = null
    var resetThrows: Throwable? = null
    var classifyCount = 0
    var resetCount = 0
    val tokenizedTexts = mutableListOf<String>()

    override fun lastError(): String = lastErrorMessage

    override fun load(
        modelPath: String,
        classifierPath: String,
        labelMapPath: String,
        nCtx: Int,
    ): Boolean = loadResult

    override fun tokenize(text: String, addBos: Boolean): IntArray? {
        tokenizedTexts += text
        onStep(10)
        tokenizeThrows?.let { throw it }
        return when {
            text == "pause" || text == "go back a minute" || text == "Go back to 3 minutes." ||
                text == "hello" || text == "rename my bookmark" -> intArrayOf(10)

            else -> intArrayOf(1, 10, 2)
        }
    }

    override fun classify(promptTokenIds: IntArray, poolStart: Int, poolEnd: Int): String? {
        onStep(5)
        classifyCount++
        return classifyLabel
    }

    override fun reset() {
        resetCount++
        resetThrows?.let { throw it }
    }

    override fun release() = Unit
}
