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
class LocalVoiceModelControllerTest {

    /** Model manager whose TTS install can be held mid-download. */
    private class FakeModelManager(context: Context) : ModelManager(context, ttsLatestUrl = "unused") {
        val enteredDownload = CompletableDeferred<Unit>()

        /** Completed by default, so plain loads finish; tests needing a mid-download revoke install a fresh gate. */
        var holdDownload = CompletableDeferred<Unit>().apply { complete(Unit) }
        var downloadResult: Result<Unit> = Result.success(Unit)
        override suspend fun ensureLocalVoiceModel(): Result<Unit> {
            enteredDownload.complete(Unit)
            holdDownload.await()
            return downloadResult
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
        val load = CoroutineScope(Dispatchers.IO).async { controller.ensureLoaded() }
        manager.enteredDownload.await()
        // Release while the download is in flight: the load's epoch goes stale.
        controller.release()
        manager.holdDownload.complete(Unit)
        val result = withTimeout(10_000) { load.await() }
        assertNull("a revoked load must not return an engine", result)
        assertEquals("a revoked load must settle, never stay Loading", TtsModelState.Released, controller.state.value)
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
    fun `a delete sticks and only an explicit download loads again`() = runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = FakeModelManager(context)
        val factory = RecordingFactory()
        val controller = controller(manager, factory, context)
        withTimeout(10_000) { controller.ensureLoaded() }
        controller.delete()
        assertEquals(TtsModelState.Absent, controller.state.value)
        // Routing's auto-load is never forced, so deletion sticks.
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
    fun `delete survives controller recreation until an explicit re-download`() = runBlocking {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = FakeModelManager(context)
        val factory = RecordingFactory()
        val controller = controller(manager, factory, context)
        withTimeout(10_000) { controller.ensureLoaded() }
        controller.delete()
        // A RECREATED controller (process restart) reads the persisted flag.
        val recreated = controller(manager, factory, context)
        assertNull(recreated.ensureLoaded())
        assertEquals(TtsModelState.Absent, recreated.state.value)
        // An explicit download clears the persisted flag and loads again.
        manager.holdDownload = CompletableDeferred<Unit>().apply { complete(Unit) }
        withTimeout(10_000) { recreated.downloadAndWait() }
        assertTrue(recreated.loadedEngine() != null)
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
}
