package au.com.shiftyjelly.pocketcasts.voicecontrol.model

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.ModelFile
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.ModelSpec
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Robolectric stubs `Os.rename` to a no-op; this shadow performs the real rename. */
@org.robolectric.annotation.Implements(android.system.Os::class)
class ShadowOsRealRename {
    companion object {
        @JvmStatic
        fun rename(source: String, dest: String) {
            if (!java.io.File(source).renameTo(java.io.File(dest))) {
                throw android.system.ErrnoException("rename", android.system.OsConstants.EBADF)
            }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(shadows = [ShadowOsRealRename::class])
class ModelManagerTest {
    @get:Rule val tempDir = TemporaryFolder()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun `reports a backend model as ready only when every required file is present`() {
        val manager = ModelManager(context, ttsLatestUrl = "http://127.0.0.1:1/latest.json").apply { filesDir = tempDir.root }
        val spec = ModelSpec(
            files = listOf(ModelFile(url = "https://example/a.ort", filename = "a.ort")),
            targetDir = "sensevoice-model",
        )
        assertFalse(manager.isModelReady(spec))

        val dir = File(tempDir.root, "sensevoice-model").apply { mkdirs() }
        File(dir, "a.ort").writeText("fake model")

        assertTrue(manager.isModelReady(spec))
    }

    @Test
    fun `a completed ASR model download alone does not report Ready`() {
        val body = "fake model bytes".toByteArray()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/a.ort") { exchange ->
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val manager = ModelManager(context, ttsLatestUrl = "http://127.0.0.1:1/latest.json").apply { filesDir = tempDir.root }
            val spec = ModelSpec(
                files = listOf(
                    ModelFile(url = "http://127.0.0.1:${server.address.port}/a.ort", filename = "a.ort"),
                ),
                targetDir = "sensevoice-model",
            )
            val result = runBlocking { manager.ensureModel(spec) }
            assertTrue(result.isSuccess)
            // The ASR model is only half the set: the LFM model downloads after it, so the
            // screen must not show Ready before ensureLfmModel succeeds. The per-file
            // progress report stays, but no Ready claim is made here.
            val state = manager.downloadState.value
            assertFalse("ASR download alone must not claim Ready, was $state", state is ModelDownloadState.Ready)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `an ASR download with the LFM model already cached ends Ready, not Downloading`() {
        val manager = ModelManager(context, ttsLatestUrl = "http://127.0.0.1:1/latest.json").apply { filesDir = tempDir.root }

        // Cache the LFM set: a manifest the manager parses plus asset files at the
        // declared byte lengths (the cache check is length-based, like production).
        fun assetJson(name: String, bytes: Long) = """"$name":{"url":"http://unused/$name","bytes":$bytes,"sha256":"x"}"""
        val modelBytes = 10L
        val classifierBytes = 20L
        val labelBytes = 30L
        val manifest = """
            {"version":"t","router_input_format":"english_v1","assets":{
              ${assetJson("model.gguf", modelBytes)},
              ${assetJson("classifier.bin", classifierBytes)},
              ${assetJson("label_map.json", labelBytes)}
            }}
        """.trimIndent()
        val lfmDir = File(manager.filesDir, "function-call")
        lfmDir.mkdirs()
        File(lfmDir, "manifest.json").writeText(manifest)
        File(lfmDir, "model.gguf").writeText("a".repeat(modelBytes.toInt()))
        File(lfmDir, "classifier.bin").writeText("b".repeat(classifierBytes.toInt()))
        File(lfmDir, "label_map.json").writeText("c".repeat(labelBytes.toInt()))
        assertTrue(manager.isLfmModelReady())

        val body = "fake model bytes".toByteArray()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/a.ort") { exchange ->
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val spec = ModelSpec(
                files = listOf(
                    ModelFile(url = "http://127.0.0.1:${server.address.port}/a.ort", filename = "a.ort"),
                ),
                targetDir = "sensevoice-model",
            )
            val result = runBlocking {
                manager.ensureModel(spec)
                // The service's ensureModelsReady calls ensureLfmModel after the ASR
                // download; with the LFM set cached it takes the early return.
                manager.ensureLfmModel()
            }
            assertTrue(result.isSuccess)
            // The ASR download left the state at Downloading(100); the cached LFM set
            // must resolve it to Ready, not leave the row stuck at "Downloading 100%".
            assertEquals(ModelDownloadState.Ready, manager.downloadState.value)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `downloadModel reports Failed when the download cannot connect`() {
        val manager = ModelManager(context, ttsLatestUrl = "http://127.0.0.1:1/latest.json").apply { filesDir = tempDir.root }
        val spec = ModelSpec(
            files = listOf(
                ModelFile(url = "http://127.0.0.1:1/a.ort", filename = "a.ort"),
            ),
            targetDir = "sensevoice-model",
        )
        val result = runBlocking { manager.ensureModel(spec) }
        assertTrue(result.isFailure)
        val state = manager.downloadState.value
        assertTrue("expected Failed, was $state", state is ModelDownloadState.Failed)
        assertTrue((state as ModelDownloadState.Failed).reason.isNotBlank())
    }

    @Test
    fun `local voice model is discovered through latest-json and verified against its manifest`() {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val latestUrl = "http://127.0.0.1:${server.address.port}/latest.json"
        val manager = ModelManager(context, ttsLatestUrl = latestUrl).apply { filesDir = tempDir.root }
        assertFalse(manager.isLocalVoiceModelVerified())

        val fileBytes = mapOf(
            "tts.json" to "engine-manifest".toByteArray(),
            "voice.bin" to "voice-bytes".toByteArray(),
            "duration_predictor.int8.onnx" to "dp".toByteArray(),
            "text_encoder.int8.onnx" to "te".toByteArray(),
            "vector_estimator.int8.onnx" to "ve".toByteArray(),
            "vocoder.int8.onnx" to "voc".toByteArray(),
            "unicode_indexer.bin" to "ui".toByteArray(),
        )
        fun sha(b: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
        val assets = org.json.JSONObject()
        for ((name, bytes) in fileBytes) {
            assets.put(name, org.json.JSONObject().put("url", "http://REPLACEHOST/$name").put("bytes", bytes.size.toLong()).put("sha256", sha(bytes)))
        }
        val manifestBody = org.json.JSONObject().put("version", "2026-05-11").put("assets", assets).toString()

        // One discovery document, like the function-call router: latest.json
        // IS the release manifest, carrying each file's url, size and sha256.
        server.createContext("/latest.json") { exchange ->
            val resolved = manifestBody.replace("REPLACEHOST", "127.0.0.1:${server.address.port}")
            val body = resolved.toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        for ((name, bytes) in fileBytes) {
            server.createContext("/$name") { exchange ->
                exchange.responseHeaders.add("Content-Length", bytes.size.toLong().toString())
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
        }
        server.start()
        try {
            val staging = manager.localVoiceStagingDir()
            kotlinx.coroutines.runBlocking { manager.downloadLocalVoiceModelInto(staging) }
            manager.promoteLocalVoiceStaging(staging)
            assertTrue(
                "not ready: dir=" + manager.ttsDir.listFiles()?.joinToString { it.name },
                manager.isLocalVoiceModelVerified(),
            )
            assertEquals(
                "tts.json content",
                fileBytes["tts.json"]!!.decodeToString(),
                File(manager.ttsDir, "tts.json").readText(),
            )
            // The verified manifest is retained, so a later delete-check can
            // match the release identity it installed.
            assertTrue("manifest missing", File(manager.ttsDir, "manifest.json").exists())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `a bad manifest asset is refused and nothing is labeled ready`() {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val latestUrl = "http://127.0.0.1:${server.address.port}/latest.json"
        val manager = ModelManager(context, ttsLatestUrl = latestUrl).apply { filesDir = tempDir.root }
        server.createContext("/latest.json") { exchange ->
            // Asset entry whose name escapes the directory: refused by the parser.
            val body = """
                {"version":"2026-05-11","assets":{
                  "../escape.bin":{"url":"http://127.0.0.1/x","bytes":3,"sha256":"ab"}
                }}
            """.toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            try {
                kotlinx.coroutines.runBlocking { manager.downloadLocalVoiceModelInto(manager.localVoiceStagingDir()) }
                fail("a bad manifest asset must be refused")
            } catch (expected: Exception) {
                // refused
            }
            assertFalse(manager.isLocalVoiceModelVerified())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `a manifest missing a required file is refused so readiness never describes a partial install`() {
        val manager = ModelManager(context, ttsLatestUrl = "http://127.0.0.1:1/latest.json").apply { filesDir = tempDir.root }
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/latest.json") { exchange ->
            // Complete-looking release minus vocoder.int8.onnx.
            val body = """
                {"version":"2026-05-11","assets":{
                  "duration_predictor.int8.onnx":{"url":"http://127.0.0.1/a","bytes":3,"sha256":"${"a".repeat(64)}"},
                  "text_encoder.int8.onnx":{"url":"http://127.0.0.1/b","bytes":3,"sha256":"${"b".repeat(64)}"},
                  "vector_estimator.int8.onnx":{"url":"http://127.0.0.1/c","bytes":3,"sha256":"${"c".repeat(64)}"},
                  "tts.json":{"url":"http://127.0.0.1/d","bytes":3,"sha256":"${"d".repeat(64)}"},
                  "unicode_indexer.bin":{"url":"http://127.0.0.1/e","bytes":3,"sha256":"${"e".repeat(64)}"},
                  "voice.bin":{"url":"http://127.0.0.1/f","bytes":3,"sha256":"${"f".repeat(64)}"}
                }}
            """.toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            try {
                kotlinx.coroutines.runBlocking { manager.downloadLocalVoiceModelInto(manager.localVoiceStagingDir()) }
                fail("partial manifest must be refused")
            } catch (expected: Exception) {
                // refused
            }
            assertFalse(manager.isLocalVoiceModelVerified())
        } finally {
            server.stop(0)
        }
    }

    /** Builds a discovery server serving a Supertonic manifest for [fileBytes]. */
    private fun ttsServer(fileBytes: Map<String, ByteArray>, version: String): com.sun.net.httpserver.HttpServer {
        fun sha(b: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
        val assets = org.json.JSONObject()
        for ((name, bytes) in fileBytes) {
            assets.put(name, org.json.JSONObject().put("url", "http://REPLACEHOST/$name").put("bytes", bytes.size.toLong()).put("sha256", sha(bytes)))
        }
        val manifestBody = org.json.JSONObject().put("version", version).put("assets", assets).toString()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/latest.json") { exchange ->
            val body = manifestBody.replace("REPLACEHOST", "127.0.0.1:${server.address.port}").toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        for ((name, bytes) in fileBytes) {
            server.createContext("/$name") { exchange ->
                exchange.responseHeaders.add("Content-Length", bytes.size.toLong().toString())
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
        }
        server.start()
        return server
    }

    private val ttsFileBytes = mapOf(
        "tts.json" to "engine-manifest".toByteArray(),
        "voice.bin" to "voice-bytes".toByteArray(),
        "duration_predictor.int8.onnx" to "dp".toByteArray(),
        "text_encoder.int8.onnx" to "te".toByteArray(),
        "vector_estimator.int8.onnx" to "ve".toByteArray(),
        "vocoder.int8.onnx" to "voc".toByteArray(),
        "unicode_indexer.bin" to "ui".toByteArray(),
    )

    @Test
    fun `a voice install never writes recognition download state, even while its own progress advances`() {
        val server = ttsServer(ttsFileBytes, "2026-05-11")
        val manager = ModelManager(context, ttsLatestUrl = "http://127.0.0.1:${server.address.port}/latest.json").apply { filesDir = tempDir.root }
        val progress = mutableListOf<Int>()
        try {
            assertEquals(ModelDownloadState.NotStarted, manager.downloadState.value)
            kotlinx.coroutines.runBlocking {
                manager.downloadLocalVoiceModelInto(manager.localVoiceStagingDir()) { progress += it }
            }
            assertTrue("voice progress advanced", progress.isNotEmpty())
            assertEquals(
                "recognition state untouched by the shared downloader",
                ModelDownloadState.NotStarted,
                manager.downloadState.value,
            )
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `staging a different release wipes the older release's staged bytes`() {
        val server = ttsServer(ttsFileBytes, "2026-05-12")
        val manager = ModelManager(context, ttsLatestUrl = "http://127.0.0.1:${server.address.port}/latest.json").apply { filesDir = tempDir.root }
        try {
            // Leftovers of release A: its manifest (different version) plus a
            // partial asset — the install must not keep any of it.
            val staging = manager.localVoiceStagingDir()
            staging.mkdirs()
            java.io.File(staging, "manifest.json").writeText("{\"version\":\"2026-05-11\"}")
            java.io.File(staging, "voice.bin").writeText("stale-A-bytes")
            kotlinx.coroutines.runBlocking { manager.downloadLocalVoiceModelInto(staging) }
            val names = staging.listFiles()?.map { it.name }?.toSet() ?: emptySet()
            assertTrue("new release staged", names.containsAll(ttsFileBytes.keys))
            assertTrue("staged manifest is the new release", java.io.File(staging, "manifest.json").readText().contains("2026-05-12"))
            assertTrue("no stale A asset bytes", java.io.File(staging, "voice.bin").readText() == "voice-bytes")
        } finally {
            server.stop(0)
        }
    }
}
