@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package au.com.shiftyjelly.pocketcasts.voicecontrol.tts

import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlRuleState
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.ModelsReadyCondition
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsVoiceMappingTest {
    @Test
    fun `supertonic languages resolve to the supertonic model`() {
        for (tag in listOf("en", "en-US", "en-GB", "de", "de-DE", "es", "es-419", "fr", "ja", "ko")) {
            val resolved = TtsVoiceMapping.resolveLocalModel(tag)
            assertTrue("tag $tag should resolve to a Supertonic family, got $resolved", resolved != null && TtsVoiceMapping.SUPERTONIC_LANGUAGES.contains(TtsVoiceMapping.primarySubtag(tag)))
        }
    }

    @Test
    fun `unmapped languages resolve to null`() {
        for (tag in listOf("it", "nl", "pt", "ru", "sv", "", "enx", "zz")) {
            assertNull(TtsVoiceMapping.resolveLocalModel(tag))
        }
    }

    @Test
    fun `mandarin aliases resolve to mandarin`() {
        for (tag in listOf("zh", "zh-CN", "zh-SG", "zh-Hans", "cmn", "zh-Hans-CN")) {
            assertEquals("zh", TtsVoiceMapping.resolveLocalModel(tag))
        }
    }

    @Test
    fun `cantonese aliases resolve to cantonese`() {
        for (tag in listOf("yue", "yue-HK", "zh-HK", "zh-MO", "zh-Hant-HK")) {
            assertEquals("yue", TtsVoiceMapping.resolveLocalModel(tag))
        }
    }

    @Test
    fun `generic chinese resolves to mandarin`() {
        assertEquals("zh", TtsVoiceMapping.resolveLocalModel("zh-TW"))
        assertEquals("zh", TtsVoiceMapping.resolveLocalModel("zh-Hant"))
    }
}

class PhraseCacheTest {
    @Test
    fun `put then get returns the entry`() {
        val cache = PhraseCache()
        val entry = PhraseCache.Entry(floatArrayOf(0f, 1f, 2f), 44_100)
        cache.put("model", "Paused.", 0, entry)
        assertEquals(entry, cache.get("model", "Paused.", 0))
    }

    @Test
    fun `different keys do not collide`() {
        val cache = PhraseCache()
        val entry = PhraseCache.Entry(floatArrayOf(0f), 44_100)
        cache.put("model", "Paused.", 0, entry)
        assertNull(cache.get("model", "Paused.", 1))
        assertNull(cache.get("other", "Paused.", 0))
        assertNull(cache.get("model", "Resumed.", 0))
        assertNull(cache.get("model", "Resumed.", 1))
    }

    @Test
    fun `lru eviction respects the byte budget`() {
        val cache = PhraseCache(capacityBytes = 8_000)
        val entry = PhraseCache.Entry(FloatArray(1_000), 44_100) // 4 KB
        cache.put("m", "a", 0, entry)
        cache.put("m", "b", 0, entry)
        cache.put("m", "c", 0, entry)
        assertTrue(cache.totalCachedBytes <= 8_000L)
        // Least-recently-used went out first.
        assertNull(cache.get("m", "a", 0))
        assertEquals(entry, cache.get("m", "c", 0))
    }

    @Test
    fun `evictModel drops only that model`() {
        val cache = PhraseCache()
        val entry = PhraseCache.Entry(floatArrayOf(0f), 44_100)
        cache.put("m1", "a", 0, entry)
        cache.put("m2", "a", 0, entry)
        cache.evictModel("m1")
        assertNull(cache.get("m1", "a", 0))
        assertEquals(entry, cache.get("m2", "a", 0))
    }

    @Test
    fun `re-put updates in place without growth`() {
        val cache = PhraseCache()
        val e1 = PhraseCache.Entry(floatArrayOf(0f), 44_100)
        val e2 = PhraseCache.Entry(floatArrayOf(1f, 2f), 44_100)
        cache.put("m", "a", 0, e1)
        cache.put("m", "a", 0, e2)
        assertEquals(e2, cache.get("m", "a", 0))
        assertEquals(e2.samples.size * 4L, cache.totalCachedBytes.toLong())
    }
}

@OptIn(ExperimentalCoroutinesApi::class)

/** Owner-side default for [LocalModelOwner.requestLoad] in fakes: the ticket boundary is the call; run on Unconfined. */
private fun LocalModelOwner.requestLoadForTest(onLoaded: suspend (SupersessionAwareLocalTts) -> Unit) {
    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
        val e = ensureLoaded() ?: return@launch
        onLoaded(e)
    }
}

class RoutingTtsEngineTest {
    private class RecordingEngine : TtsEngine {
        var warmed: String? = null
        val spoken = mutableListOf<Pair<String, String>>()
        var released = false
        var result = true

        /** When set, speak parks here until completed — in-flight system audio. */
        var speakGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

        /** True once interrupt() retired an in-flight utterance. */
        @Volatile var interrupted = false
        override suspend fun warmUp(language: String) {
            warmed = language
        }
        override suspend fun speak(text: String, language: String): Boolean {
            speakGate?.await()
            spoken += text to language
            return result
        }
        override fun interrupt() {
            interrupted = true
            speakGate?.complete(Unit)
        }
        override fun release() {
            released = true
        }
    }

    private class FakeLocalEngine : SupersessionAwareLocalTts {
        var result = LocalSpeakOutcome.PLAYED
        var throwOnSpeak: Exception? = null
        val spoken = mutableListOf<Pair<String, String>>()
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        override suspend fun speak(text: String, language: String): Boolean = when (speakOrSuperseded(text, language)) {
            LocalSpeakOutcome.PLAYED -> true
            else -> false
        }
        /** When set, speakOrSuperseded parks here before returning [result] — a held continuation. */
        var holdGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        override suspend fun speakOrSuperseded(text: String, language: String): LocalSpeakOutcome {
            throwOnSpeak?.let { throw it }
            holdGate?.await()
            events += "speak:$text"
            spoken += text to language
            return result
        }
        override fun interrupt() {
            events += "interrupt"
        }
        override fun release() {}
        override suspend fun warmUp(language: String) {}
        override fun prefill(texts: List<String>, language: String) {}
    }

    /** Owner whose resident engine can be swapped mid-test (remove = release-style revoke). */
    private class MutableModelOwner(local: SupersessionAwareLocalTts?) : LocalModelOwner {
        @Volatile var local: SupersessionAwareLocalTts? = local
        override fun loadedEngine(): SupersessionAwareLocalTts? = local
        override val currentState: TtsModelState get() = if (local == null) TtsModelState.Absent else TtsModelState.Loaded
        override suspend fun ensureLoaded(force: Boolean): SupersessionAwareLocalTts? = local
        override fun requestLoad(onLoaded: suspend (SupersessionAwareLocalTts) -> Unit) = requestLoadForTest(onLoaded)
        override fun release() {
            local = null
        }
        override suspend fun delete() {
            local = null
        }
    }

    private class FakeModelOwner(val local: SupersessionAwareLocalTts?) : LocalModelOwner {
        override fun loadedEngine(): SupersessionAwareLocalTts? = local
        override val currentState: TtsModelState get() = if (local == null) TtsModelState.Absent else TtsModelState.Loaded
        override suspend fun ensureLoaded(force: Boolean): SupersessionAwareLocalTts? = local
        override fun requestLoad(onLoaded: suspend (SupersessionAwareLocalTts) -> Unit) = requestLoadForTest(onLoaded)
        override fun release() {}
        override suspend fun delete() {}
    }

    /**
     * Owner whose model is NOT loaded until something calls ensureLoaded —
     * the production bootstrap path: `triggerLoad` must go through THIS
     * controller's load, not a separate instance's engine.
     */
    private class LoadableModelOwner(private val local: SupersessionAwareLocalTts) : LocalModelOwner {
        private var loaded: SupersessionAwareLocalTts? = null
        var loadCount = 0
        override fun loadedEngine(): SupersessionAwareLocalTts? = loaded
        override val currentState: TtsModelState get() = if (loaded == null) TtsModelState.Absent else TtsModelState.Loaded
        override suspend fun ensureLoaded(force: Boolean): SupersessionAwareLocalTts? {
            loadCount += 1
            loaded = local
            return loaded
        }
        override fun requestLoad(onLoaded: suspend (SupersessionAwareLocalTts) -> Unit) = requestLoadForTest(onLoaded)
        override fun release() {
            loaded = null
        }
        override suspend fun delete() {
            loaded = null
        }
    }

    private fun engine(
        system: RecordingEngine,
        local: FakeLocalEngine?,
        scope: CoroutineScope,
        modelsReady: Boolean = true,
    ): RoutingTtsEngine = RoutingTtsEngine(
        systemEngine = system,
        modelController = FakeModelOwner(local),
        modelsReady = ModelsReadyCondition(isReady = modelsReady),
        scope = scope,
    )

    @Test
    fun `loaded model speaks locally for a mapped language`() = runTest {
        val system = RecordingEngine()
        val local = FakeLocalEngine()
        val routing = engine(system, local, backgroundScope)
        assertTrue(routing.speak("Paused.", "en"))
        assertEquals(listOf("Paused." to "en"), local.spoken)
        assertTrue(system.spoken.isEmpty())
    }

    @Test
    fun `unmapped language uses the system voice`() = runTest {
        val system = RecordingEngine()
        val routing = engine(system, null, backgroundScope)
        assertTrue(routing.speak("Paused.", "it"))
        assertEquals(listOf("Paused." to "it"), system.spoken)
    }

    @Test
    fun `absent model uses the system voice`() = runTest {
        val system = RecordingEngine()
        val routing = engine(system, null, backgroundScope)
        assertTrue(routing.speak("Paused.", "en"))
        assertEquals(listOf("Paused." to "en"), system.spoken)
    }

    @Test
    fun `local failure falls back to the system voice for that utterance`() = runTest {
        val system = RecordingEngine()
        val local = FakeLocalEngine().apply { result = LocalSpeakOutcome.FAILED }
        val routing = engine(system, local, backgroundScope)
        assertTrue(routing.speak("Paused.", "en"))
        assertEquals(listOf("Paused." to "en"), system.spoken)
    }

    @Test
    fun `local exception falls back to the system voice`() = runTest {
        val system = RecordingEngine()
        val local = FakeLocalEngine().apply { throwOnSpeak = IllegalStateException("native gone") }
        val routing = engine(system, local, backgroundScope)
        assertTrue(routing.speak("Paused.", "en"))
        assertEquals(listOf("Paused." to "en"), system.spoken)
    }

    @Test
    fun `a released local engine falls back to the system voice`() = runTest {
        val system = RecordingEngine()
        val local = FakeLocalEngine().apply { result = LocalSpeakOutcome.RELEASED }
        val routing = engine(system, local, backgroundScope)
        assertTrue(routing.speak("Paused.", "en"))
        assertEquals(listOf("Paused." to "en"), system.spoken)
    }

    @Test
    fun `superseded local job does not fall back`() = runTest {
        val system = RecordingEngine()
        val local = FakeLocalEngine().apply { result = LocalSpeakOutcome.SUPERSEDED }
        val routing = engine(system, local, backgroundScope)
        assertFalse(routing.speak("Paused.", "en"))
        assertTrue(system.spoken.isEmpty())
    }

    @Test
    fun `a held released utterance never speaks over its replacement`() = runTest {
        val system = RecordingEngine()
        val local = FakeLocalEngine().apply {
            result = LocalSpeakOutcome.RELEASED
            holdGate = kotlinx.coroutines.CompletableDeferred()
        }
        val owner = MutableModelOwner(local)
        val routing = RoutingTtsEngine(
            systemEngine = system,
            modelController = owner,
            modelsReady = ModelsReadyCondition(isReady = true),
            scope = backgroundScope,
        )
        // A is admitted, routed LOCAL, and parked mid-utterance.
        val a = launch { routing.speak("first", "en") }
        kotlinx.coroutines.yield() // A reaches the local engine and parks
        // The engine is removed; B is admitted and speaks over the system voice.
        owner.local = null
        assertTrue(routing.speak("second", "en"))
        assertEquals(listOf("second" to "en"), system.spoken)
        // A's continuation resumes AFTER its replacement: no fallback — B speaks.
        local.holdGate!!.complete(Unit)
        a.join()
        assertEquals("A must not speak over B", listOf("second" to "en"), system.spoken)
    }

    @Test
    fun `switching to local retires in-flight system speech`() = runTest {
        val system = RecordingEngine()
        system.speakGate = kotlinx.coroutines.CompletableDeferred()
        val local = FakeLocalEngine()
        val owner = MutableModelOwner(null)
        val routing = RoutingTtsEngine(
            systemEngine = system,
            modelController = owner,
            modelsReady = ModelsReadyCondition(isReady = true),
            scope = backgroundScope,
        )
        // A speaks on the SYSTEM voice and is parked mid-utterance.
        val a = launch { routing.speak("first", "en") }
        kotlinx.coroutines.yield() // A parks inside the system engine
        // The model finishes loading; B routes LOCAL — the system reply retires.
        owner.local = local
        assertTrue(routing.speak("second", "en"))
        assertTrue("in-flight system speech must be interrupted on the switch to local", system.interrupted)
        assertEquals(listOf("second" to "en"), local.spoken)
        a.join()
    }

    @Test
    fun `warmUp loads through the injected controller so production bootstrap cannot dead-end`() = runTest {
        val system = RecordingEngine()
        val local = FakeLocalEngine()
        val owner = LoadableModelOwner(local)
        val routing = RoutingTtsEngine(
            systemEngine = system,
            modelController = owner,
            modelsReady = ModelsReadyCondition(isReady = true),
            scope = CoroutineScope(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)),
        )
        routing.warmUp("en")
        // The load ran through the injected owner; the engine was then available
        // to real speech without any further bootstrap.
        assertEquals(1, owner.loadCount)
        assertTrue(routing.speak("Done.", "en"))
        assertEquals(listOf("Done." to "en"), local.spoken)
        assertTrue(system.spoken.isEmpty())
    }

    @Test
    fun `cancelled local utterance is rethrown and never falls back to the system voice`() = runTest {
        val system = RecordingEngine()
        val local = FakeLocalEngine().apply { throwOnSpeak = kotlinx.coroutines.CancellationException("utterance cancelled") }
        val routing = engine(system, local, backgroundScope)
        try {
            routing.speak("Paused.", "en")
            org.junit.Assert.fail("cancellation must propagate")
        } catch (expected: kotlinx.coroutines.CancellationException) {
            // The platform path was NOT invoked: a cancelled utterance is not a failure.
            assertTrue(system.spoken.isEmpty())
        }
    }

    @Test
    fun `a system-routed speak invalidates the in-flight local utterance first`() = runTest {
        val system = RecordingEngine()
        val local = FakeLocalEngine()
        val routing = engine(system, local, backgroundScope)
        // An unmapped language routes to the system voice; the previous local
        // utterance must be interrupted BEFORE the system voice speaks.
        assertTrue(routing.speak("Paused.", "it"))
        assertEquals(listOf("Paused." to "it"), system.spoken)
        assertEquals("the local engine was interrupted before the system voice spoke", listOf("interrupt"), local.events)
    }

    @Test
    fun `release releases the system engine`() = runTest {
        val system = RecordingEngine()
        val routing = engine(system, null, backgroundScope)
        routing.release()
        assertTrue(system.released)
    }
}
