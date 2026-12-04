package au.com.shiftyjelly.pocketcasts.voicecontrol.tts

import android.content.Context
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelManager
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Ownership serialization on the model controller (review, #5):
 * concurrent loads coalesce on one build, a release/delete during a load
 * revokes it before publication, and a delete sticks until an explicit
 * download.
 */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(
    shadows = [au.com.shiftyjelly.pocketcasts.voicecontrol.model.ShadowOsRealRename::class],
)
class LocalVoiceModelControllerTest {

    /** Model manager whose TTS install can be held mid-download, with real staged bytes. */
    private class FakeModelManager(context: Context) : ModelManager(context, ttsLatestUrl = "unused") {
        val enteredDownload = CompletableDeferred<Unit>()

        /** Completed by default, so plain loads finish; tests needing a mid-download revoke install a fresh gate. */
        var holdDownload = CompletableDeferred<Unit>().apply { complete(Unit) }

        /** True when the fake is cancelled while held (the real one's cancellation path). */
        @Volatile var cancelledWhileHeld = false

        /** When true, the fake throws AFTER writing the manifest (plain error, no cancellation). */
        var throwAfterWrite = false

        /** Staging content seen at download entry, per install (for resume assertions). */
        val stagingAtEntry = mutableListOf<Set<String>>()

        override suspend fun downloadLocalVoiceModelInto(staging: File, onProgress: ((percent: Int) -> Unit)?): String {
            enteredDownload.complete(Unit)
            // Stage the manifest BEFORE the hold, like the shipping install
            // (manifest first, then asset bytes) — a cancelled install leaves
            // manifest-only staging for the next one to resume.
            staging.mkdirs()
            File(staging, "manifest.json").writeText("{}")
            stagingAtEntry += staging.listFiles()?.map { it.name }?.toSet() ?: emptySet()
            try {
                holdDownload.await()
            } catch (e: kotlinx.coroutines.CancellationException) {
                cancelledWhileHeld = true
                throw e
            }
            if (throwAfterWrite) throw java.io.IOException("installer exploded after writing")
            // A complete, VERIFIED release: every required file at its
            // manifest size, so the promoted install passes
            // isLocalVoiceModelVerified (the state derives from disk).
            val manifest = org.json.JSONObject()
            manifest.put("version", "test")
            val assets = org.json.JSONObject()
            for (name in au.com.shiftyjelly.pocketcasts.voicecontrol.model.TTS_REQUIRED_FILES) {
                val content = "bytes:$name"
                File(staging, name).writeText(content)
                val digest = java.security.MessageDigest.getInstance("SHA-256").digest(content.toByteArray())
                val asset = org.json.JSONObject()
                    .put("url", "https://example.invalid/$name")
                    .put("bytes", content.length.toLong())
                    .put("sha256", digest.joinToString("") { "%02x".format(it) })
                assets.put(name, asset)
            }
            manifest.put("assets", assets)
            File(staging, "manifest.json").writeText(manifest.toString())
            return manifest.toString()
        }
    }

    /** Engine factory recording builds and gating construction. */
    private class RecordingFactory : (File, Int) -> SupersessionAwareLocalTts {
        val built = mutableListOf<RecordingEngine>()
        var holdBuild: CompletableDeferred<Unit>? = null
        val buildStarted = CompletableDeferred<Unit>()
        override fun invoke(dir: File, numThreads: Int): SupersessionAwareLocalTts {
            buildStarted.complete(Unit)
            holdBuild?.let { kotlinx.coroutines.runBlocking { it.await() } }
            return RecordingEngine().also { built += it }
        }
    }

    private class RecordingEngine : SupersessionAwareLocalTts {
        val events = mutableListOf<String>()
        override suspend fun speakOrSuperseded(text: String, language: String) = LocalSpeakOutcome.PLAYED
        override fun prefill(texts: List<String>, language: String) {}
        override fun interrupt() {}
        override fun release() {
            events += "release"
        }
        override suspend fun warmUp(language: String) {}
        override suspend fun speak(text: String, language: String) = true
    }

    /** Engine whose release() leaves a WORKER thread using the shared cache. */
    private class CacheHammerEngine(private val cache: PhraseCache) : SupersessionAwareLocalTts {
        @Volatile var stop = false
        var worker: Thread? = null
        override suspend fun speakOrSuperseded(text: String, language: String) = LocalSpeakOutcome.PLAYED
        override fun prefill(texts: List<String>, language: String) {}
        override fun interrupt() {}
        override fun release() {
            worker = Thread {
                var i = 0
                while (!stop && i < 200_000) {
                    cache.put("hammer", "t$i", 0, PhraseCache.Entry(FloatArray(4), 16_000))
                    cache.get("hammer", "t$i", 0)
                    i++
                }
            }.also { it.start() }
        }
        override suspend fun warmUp(language: String) {}
        override suspend fun speak(text: String, language: String) = true
    }

    private fun controller(
        manager: FakeModelManager,
        factory: RecordingFactory,
        context: Context,
    ) = LocalVoiceModelController(
        context = context,
        modelManager = manager,
        cache = PhraseCache(),
        playbackBufferRecorder = null,
        engineFactory = { dir, threads -> factory(dir, threads) },
    )

    @Test
    fun `a second load while loaded returns the resident engine without a second build`() = runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = FakeModelManager(context)
        val factory = RecordingFactory()
        val controller = controller(manager, factory, context)
        val first = withTimeout(10_000) { controller.ensureLoaded() }
        assertTrue(first != null)
        val second = controller.ensureLoaded()
        assertEquals(first, second)
        assertEquals(1, factory.built.size)
    }

    @Test
    fun `a release during a load revokes it and nothing publishes`() = runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = FakeModelManager(context)
        val factory = RecordingFactory()
        val controller = controller(manager, factory, context)
        manager.holdDownload = CompletableDeferred()
        val load = CoroutineScope(Dispatchers.IO).async { controller.ensureLoaded() }
        manager.enteredDownload.await()
        // Release while the download is in flight: the load's epoch goes stale.
        controller.release()
        manager.holdDownload.complete(Unit)
        val result = withTimeout(10_000) { load.await() }
        assertNull("a revoked load must not return an engine", result)
        assertEquals("a revoked load must settle, never stay Loading (nothing verified on disk)", TtsModelState.Absent, controller.state.value)
        assertNull(controller.loadedEngine())
    }

    @Test
    fun `a cancelled load is rethrown and never recorded as a failure`() = runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = FakeModelManager(context)
        val factory = RecordingFactory()
        val controller = controller(manager, factory, context)
        val load = CoroutineScope(Dispatchers.IO).async { controller.ensureLoaded() }
        manager.enteredDownload.await()
        load.cancel()
        try {
            withTimeout(10_000) { load.await() }
            fail("cancellation must propagate out of ensureLoaded")
        } catch (expected: kotlinx.coroutines.CancellationException) {
            // expected
        }
        // Give the owner's settling a moment, then assert a settled, non-failed state.
        kotlinx.coroutines.delay(100)
        assertFalse(controller.state.value is TtsModelState.Failed)
        assertFalse(controller.state.value is TtsModelState.Loading)
    }

    @Test
    fun `an engine built during a revoked load is destroyed instead of published`() = runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = FakeModelManager(context)
        val factory = RecordingFactory()
        factory.holdBuild = CompletableDeferred()
        val controller = controller(manager, factory, context)
        val load = CoroutineScope(Dispatchers.IO).async { controller.ensureLoaded() }
        manager.enteredDownload.await()
        manager.holdDownload.complete(Unit)
        factory.buildStarted.await()
        // Revoke while the engine is being constructed.
        controller.release()
        factory.holdBuild!!.complete(Unit)
        withTimeout(10_000) { load.await() }
        assertNull(controller.loadedEngine())
        // The half-built engine was released, not leaked.
        assertEquals(listOf("release"), factory.built.single().events)
    }

    @Test
    fun `a delete gates auto-load for the session and an explicit download loads again`() = runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = FakeModelManager(context)
        val factory = RecordingFactory()
        val controller = controller(manager, factory, context)
        withTimeout(10_000) { controller.ensureLoaded() }
        controller.delete()
        assertEquals(TtsModelState.Absent, controller.state.value)
        // Routing's auto-load is never forced, so the delete gates it for
        // the session.
        assertNull(controller.ensureLoaded())
        assertNull(controller.loadedEngine())
        // An explicit download is the only way back.
        manager.holdDownload = CompletableDeferred()
        val explicit = CoroutineScope(Dispatchers.IO).launch { controller.ensureLoaded(force = true) }
        manager.enteredDownload.await()
        manager.holdDownload.complete(Unit)
        withTimeout(10_000) { explicit.join() }
        assertTrue(controller.loadedEngine() != null)
    }

    @Test
    fun `delete persists across recreation until the row's Download`() = runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = FakeModelManager(context)
        val factory = RecordingFactory()
        val controller = controller(manager, factory, context)
        withTimeout(10_000) { controller.ensureLoaded() }
        controller.delete()
        // A RECREATED controller (process restart) reads the durable choice:
        // ModelsReady's automatic download SKIPS, the row shows Download.
        val recreated = controller(manager, factory, context)
        val installsBefore = manager.stagingAtEntry.size
        assertNull("auto-load is gated by the durable delete", recreated.ensureLoaded())
        assertEquals("no download was fetched", installsBefore, manager.stagingAtEntry.size)
        assertEquals("displayed state still derives from disk", TtsModelState.Absent, recreated.state.value)
        // The row's explicit Download clears the choice and downloads.
        manager.holdDownload = CompletableDeferred<Unit>().apply { complete(Unit) }
        withTimeout(10_000) { recreated.downloadAndWait() }
        assertTrue(recreated.loadedEngine() != null)
        // And it stays gone: a further recreation loads without a gate.
        val afterDownload = controller(manager, factory, context)
        withTimeout(10_000) { afterDeleteLoad(afterDownload) }
        assertTrue(afterDownload.loadedEngine() != null)
    }

    /** Auto-load on a recreated controller whose model is installed. */
    private suspend fun afterDeleteLoad(c: LocalVoiceModelController) {
        c.ensureLoaded()
    }

    @Test
    fun `ready means every manifest-listed file present at its manifest size`() = runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = FakeModelManager(context)
        val factory = RecordingFactory()
        // Install through the REAL promote path (Os shadow performs the rename).
        val c = controller(manager, factory, context)
        withTimeout(10_000) { c.ensureLoaded() }
        // Baseline: the promoted install derives Ready. release() reconciles
        // from disk on the owner, so a published Released proves the initial
        // owner work finished and the verified set is on disk.
        c.release()
        withTimeout(10_000) {
            while (c.state.value != TtsModelState.Released) kotlinx.coroutines.delay(20)
        }
        // One defect at a time, each from a valid promoted install. The
        // release reconciliation re-derives from disk deterministically on
        // the owner (FIFO after the initial derivation), so the check can
        // never race a not-yet-run initial read.
        val voice = java.io.File(manager.ttsDir, "voice.bin")
        val manifest = java.io.File(manager.ttsDir, "manifest.json")

        // A missing file: Download, not Ready.
        voice.delete()
        c.release()
        withTimeout(10_000) {
            while (c.state.value != TtsModelState.Absent) kotlinx.coroutines.delay(20)
        }
        // A wrong-length file: Download, not Ready.
        withTimeout(10_000) { c.ensureLoaded() } // repairs via a fresh install
        withTimeout(10_000) {
            while (c.state.value != TtsModelState.Loaded) kotlinx.coroutines.delay(20)
        }
        val good = voice.readText()
        voice.writeText(good + "x")
        c.release()
        withTimeout(10_000) {
            while (c.state.value != TtsModelState.Absent) kotlinx.coroutines.delay(20)
        }
        // A missing installed manifest: Download, not Ready.
        withTimeout(10_000) { c.ensureLoaded() }
        withTimeout(10_000) {
            while (c.state.value != TtsModelState.Loaded) kotlinx.coroutines.delay(20)
        }
        manifest.delete()
        c.release()
        withTimeout(10_000) {
            while (c.state.value != TtsModelState.Absent) kotlinx.coroutines.delay(20)
        }
    }

    @Test
    fun `a fresh controller derives its state from the verified install on disk`() = runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = FakeModelManager(context)
        val factory = RecordingFactory()
        // A controller built AFTER a verified install exists (process
        // restart) reads DISK, not a default: verified means Ready, not
        // Not-downloaded. The install goes through the REAL promote path
        // (the Os shadow performs the rename here as on a phone).
        val controller = controller(manager, factory, context)
        withTimeout(10_000) { controller.ensureLoaded() }
        controller.release()
        val recreated = controller(manager, factory, context)
        withTimeout(10_000) {
            while (recreated.state.value != TtsModelState.Released) kotlinx.coroutines.delay(20)
        }
        assertEquals("verified install on disk derives Ready", TtsModelState.Released, recreated.state.value)
        assertNotNull(recreated.installedSizeBytes())
        // And delete derives Absent on recreation: state tracks disk there too.
        recreated.delete()
        val afterDelete = controller(manager, factory, context)
        withTimeout(10_000) {
            while (afterDelete.state.value != TtsModelState.Absent) kotlinx.coroutines.delay(20)
        }
        assertEquals(TtsModelState.Absent, afterDelete.state.value)
    }

    @Test
    fun `release evicts the cache while the retired worker is still using it`() = runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = FakeModelManager(context)
        val cache = PhraseCache()
        val engine = CacheHammerEngine(cache)
        val controller = LocalVoiceModelController(
            context = context,
            modelManager = manager,
            cache = cache,
            playbackBufferRecorder = null,
            engineFactory = { _, _ -> engine },
        )
        withTimeout(10_000) { controller.ensureLoaded() }
        // A worker-sized population so the eviction iterates long enough to
        // overlap the retired worker's writes.
        val resident = LocalVoiceModels.SUPER_TONIC_RELEASE_NAME
        repeat(20_000) { i -> cache.put(resident, "seed$i", 0, PhraseCache.Entry(FloatArray(4), 16_000)) }
        // release() retires the engine (its worker keeps hammering the cache)
        // and then evicts the model from the SAME cache on the owner thread.
        controller.release()
        // Deterministic: wait until the owner step has retired the engine
        // (its worker exists), let the eviction overlap the hammering, then
        // stop the worker.
        withTimeout(30_000) {
            while (engine.worker == null) kotlinx.coroutines.delay(5)
            kotlinx.coroutines.delay(100)
        }
        engine.stop = true
        engine.worker?.join(30_000)
        // The cache survives concurrent use and stays usable and coherent.
        cache.put("hammer", "probe", 0, PhraseCache.Entry(FloatArray(4), 16_000))
        assertNotNull(cache.get("hammer", "probe", 0))
        assertTrue("byte accounting never goes negative", cache.totalCachedBytes >= 0)
        withTimeout(30_000) {
            while (cache.get(resident, "seed0", 0) != null) kotlinx.coroutines.delay(5)
        }
    }

    /** download() plus a deterministic wait for the load it triggers. */
    private suspend fun LocalVoiceModelController.downloadAndWait() {
        download()
        withTimeout(10_000) {
            while (state.value !is TtsModelState.Loaded) kotlinx.coroutines.delay(20)
        }
    }

    @Test
    fun `concurrent loads coalesce on one build`() = runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = FakeModelManager(context)
        val factory = RecordingFactory()
        val controller = controller(manager, factory, context)
        val a = CoroutineScope(Dispatchers.IO).async { controller.ensureLoaded() }
        val b = CoroutineScope(Dispatchers.IO).async { controller.ensureLoaded() }
        manager.enteredDownload.await()
        manager.holdDownload.complete(Unit)
        val (ea, eb) = withTimeout(10_000) { a.await() to b.await() }
        assertEquals(ea, eb)
        assertEquals(1, factory.built.size)
    }

    @Test
    fun `two loads held in the download phase join one install`() = runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = FakeModelManager(context)
        val factory = RecordingFactory()
        val controller = controller(manager, factory, context)
        manager.holdDownload = CompletableDeferred()
        val a = CoroutineScope(Dispatchers.IO).async { controller.ensureLoaded() }
        manager.enteredDownload.await()
        // The second load enters while the first is still mid-download: it
        // must JOIN, never start a second install (two publishes leak one).
        val b = CoroutineScope(Dispatchers.IO).async { controller.ensureLoaded() }
        kotlinx.coroutines.delay(100)
        manager.holdDownload.complete(Unit)
        val (ea, eb) = withTimeout(10_000) { a.await() to b.await() }
        assertEquals("joined loads observe one engine", ea, eb)
        assertEquals("one build, one publish", 1, factory.built.size)
    }

    @Test
    fun `a load admitted before release settles without publishing`() = runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = FakeModelManager(context)
        val factory = RecordingFactory()
        val controller = controller(manager, factory, context)
        val load = CoroutineScope(Dispatchers.IO).async { controller.ensureLoaded() }
        manager.enteredDownload.await()
        // Release queues BEHIND the in-flight install (owner serialization):
        // when it lands, the ticket is revoked and the finished download must
        // never promote or publish.
        controller.release()
        manager.holdDownload.complete(Unit)
        val result = withTimeout(10_000) { load.await() }
        assertNull(result)
        assertEquals("nothing verified on disk settles Absent (Download offered, resumable)", TtsModelState.Absent, controller.state.value)
        assertNull(controller.loadedEngine())
        assertEquals("nothing was ever built", 0, factory.built.size)
    }

    @Test
    fun `a delete during an install leaves nothing installed or staged`() = runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = FakeModelManager(context)
        val factory = RecordingFactory()
        val controller = controller(manager, factory, context)
        // Gate the install BEFORE the load starts, so the download is
        // deterministically in flight when delete queues.
        manager.holdDownload = CompletableDeferred()
        val load = CoroutineScope(Dispatchers.IO).async { controller.ensureLoaded() }
        manager.enteredDownload.await()
        // Delete queues behind the in-flight install (owner serialization):
        // when it lands, the ticket is revoked and the finished staged files
        // are discarded, never promoted.
        controller.delete()
        manager.holdDownload.complete(Unit)
        withTimeout(10_000) { load.await() }
        assertEquals(TtsModelState.Absent, controller.state.value)
        assertNull(controller.loadedEngine())
        assertEquals(0, factory.built.size)
        assertFalse("live directory stays empty", manager.ttsDir.exists() && manager.ttsDir.listFiles()?.isNotEmpty() == true)
        assertFalse(
            "no staging directory survives",
            manager.filesDir.listFiles()?.any { it.name.contains("-staging-") } == true,
        )
    }
    @Test
    fun `a load queued before a release settles without a download or build`() = runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = FakeModelManager(context)
        val factory = RecordingFactory()
        val controller = controller(manager, factory, context)
        manager.holdDownload = CompletableDeferred()
        val a = CoroutineScope(Dispatchers.IO).async { controller.ensureLoaded() }
        manager.enteredDownload.await()
        controller.release()
        manager.holdDownload.complete(Unit)
        assertNull("a revoked load returns null", withTimeout(10_000) { a.await() })
        assertEquals("nothing verified on disk settles Absent (Download offered, resumable)", TtsModelState.Absent, controller.state.value)
        assertEquals("no build", 0, factory.built.size)
    }

    @Test
    fun `download then delete ends absent`() = runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = FakeModelManager(context)
        val factory = RecordingFactory()
        val controller = controller(manager, factory, context)
        manager.holdDownload = CompletableDeferred()
        controller.download()
        manager.enteredDownload.await()
        controller.delete()
        manager.holdDownload.complete(Unit)
        withTimeout(10_000) {
            while (manager.stagingAtEntry.size < 1) kotlinx.coroutines.delay(20)
            kotlinx.coroutines.delay(200) // let the stale install finish unwinding
        }
        assertEquals(TtsModelState.Absent, controller.state.value)
        assertNull(controller.loadedEngine())
        assertEquals(0, factory.built.size)
    }

    @Test
    fun `a release during an install keeps staging and the next install resumes it`() = runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = FakeModelManager(context)
        val factory = RecordingFactory()
        val controller = controller(manager, factory, context)
        manager.holdDownload = CompletableDeferred()
        val a = CoroutineScope(Dispatchers.IO).async { controller.ensureLoaded() }
        manager.enteredDownload.await()
        controller.release()
        withTimeout(10_000) {
            while (!manager.cancelledWhileHeld) kotlinx.coroutines.delay(20)
        }
        // Ruling: a release keeps the staged bytes (resumable); only delete
        // discards staging.
        assertTrue("staging survives a release", manager.localVoiceStagingDir().exists())
        assertEquals("staged-but-unverified settles Absent: Download offered, resumable", TtsModelState.Absent, controller.state.value)
        // The next install starts fresh on the controller's scope and finds
        // the staged manifest (resume, not restart).
        manager.holdDownload = CompletableDeferred()
        controller.download()
        manager.enteredDownload.await()
        assertTrue("C's install saw the staged manifest", manager.stagingAtEntry.last().contains("manifest.json"))
        manager.holdDownload.complete(Unit)
        withTimeout(10_000) {
            while (controller.loadedEngine() == null) kotlinx.coroutines.delay(20)
        }
        assertEquals("only C built an engine", 1, factory.built.size)
        assertNull("A was revoked and stays null", withTimeout(10_000) { a.await() })
    }

    @Test
    fun `an old install finishing after a release never publishes and does not block the next install`() = runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = FakeModelManager(context)
        val factory = RecordingFactory()
        val controller = controller(manager, factory, context)
        manager.holdDownload = CompletableDeferred()
        val a = CoroutineScope(Dispatchers.IO).async { controller.ensureLoaded() }
        manager.enteredDownload.await()
        // UNDISPATCHED so B's ticket is captured BEFORE the revoke.
        val b = CoroutineScope(Dispatchers.IO).async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { controller.ensureLoaded() }
        controller.release()
        withTimeout(10_000) {
            while (controller.state.value != TtsModelState.Absent) kotlinx.coroutines.delay(20)
        }
        assertEquals("unverified disk settles Absent while the download is still held", TtsModelState.Absent, controller.state.value)
        // The next load waits behind the old install, then starts its own.
        manager.holdDownload = CompletableDeferred()
        val c = CoroutineScope(Dispatchers.IO).async { controller.ensureLoaded(force = true) }
        kotlinx.coroutines.delay(100)
        manager.holdDownload.complete(Unit) // old download returns success
        assertNull("A gets null", withTimeout(10_000) { a.await() })
        assertNull("B gets null", withTimeout(10_000) { b.await() })
        manager.enteredDownload.await() // C's download starts after A finished
        manager.holdDownload = CompletableDeferred<Unit>().apply { complete(Unit) }
        withTimeout(10_000) {
            while (controller.loadedEngine() == null) kotlinx.coroutines.delay(20)
            c.await()
        }
        assertEquals("only C built an engine", 1, factory.built.size)
        assertEquals(TtsModelState.Loaded, controller.state.value)
    }

    @Test
    fun `an installer that throws after writing keeps staging and reports Failed until delete`() = runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = FakeModelManager(context)
        val factory = RecordingFactory()
        val controller = controller(manager, factory, context)
        manager.holdDownload = CompletableDeferred<Unit>().apply { complete(Unit) }
        manager.throwAfterWrite = true
        withTimeout(10_000) { controller.ensureLoaded(force = true) }
        assertTrue(controller.state.value is TtsModelState.Failed)
        assertTrue("staging stays after a plain failure", manager.localVoiceStagingDir().exists())
        controller.delete()
        assertFalse("delete removes staging", manager.localVoiceStagingDir().exists())
        assertEquals(TtsModelState.Absent, controller.state.value)
    }

    @Test
    fun `a delete during an install leaves nothing installed or staged even when the write then succeeds`() = runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = FakeModelManager(context)
        val factory = RecordingFactory()
        val controller = controller(manager, factory, context)
        manager.holdDownload = CompletableDeferred()
        val load = CoroutineScope(Dispatchers.IO).launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            controller.ensureLoaded()
        }
        manager.enteredDownload.await()
        controller.delete()
        assertEquals(TtsModelState.Absent, controller.state.value)
        manager.holdDownload.complete(Unit)
        withTimeout(10_000) {
            load.join()
            kotlinx.coroutines.delay(200)
        }
        assertNull(controller.loadedEngine())
        assertEquals(0, factory.built.size)
        assertFalse("no staged bytes survive", manager.localVoiceStagingDir().exists())
        assertFalse("live dir empty", manager.ttsDir.exists() && manager.ttsDir.listFiles()?.isNotEmpty() == true)
    }

    @Test
    fun `a requestLoad admitted at the boundary is revoked by a release and never prefills`() = runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = FakeModelManager(context)
        val factory = RecordingFactory()
        val controller = controller(manager, factory, context)
        manager.holdDownload = CompletableDeferred()
        var prefilled = false
        // The ticket is captured HERE (the router->owner request boundary),
        // synchronously with the call.
        controller.requestLoad {
            prefilled = true
        }
        manager.enteredDownload.await()
        kotlinx.coroutines.delay(200)
        controller.release()
        manager.holdDownload.complete(Unit)
        withTimeout(10_000) {
            while (!manager.cancelledWhileHeld) kotlinx.coroutines.delay(20)
            kotlinx.coroutines.delay(200)
        }
        assertEquals("nothing verified on disk settles Absent (Download offered, resumable)", TtsModelState.Absent, controller.state.value)
        assertEquals("revoked request builds nothing", 0, factory.built.size)
        assertFalse("revoked request never prefills", prefilled)
    }
}
