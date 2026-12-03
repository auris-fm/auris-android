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
        cache.put("model", "Paused.", "en", 0, entry)
        assertEquals(entry, cache.get("model", "Paused.", "en", 0))
    }

    @Test
    fun `different keys do not collide`() {
        val cache = PhraseCache()
        val entry = PhraseCache.Entry(floatArrayOf(0f), 44_100)
        cache.put("model", "Paused.", "en", 0, entry)
        assertNull(cache.get("model", "Paused.", "de", 0))
        assertNull(cache.get("model", "Paused.", "en", 1))
        assertNull(cache.get("other", "Paused.", "en", 0))
        assertNull(cache.get("model", "Resumed.", "en", 0))
    }

    @Test
    fun `lru eviction respects the byte budget`() {
        val cache = PhraseCache(capacityBytes = 8_000)
        val entry = PhraseCache.Entry(FloatArray(1_000), 44_100) // 4 KB
        cache.put("m", "a", "en", 0, entry)
        cache.put("m", "b", "en", 0, entry)
        cache.put("m", "c", "en", 0, entry)
        assertTrue(cache.totalCachedBytes <= 8_000L)
        // Least-recently-used went out first.
        assertNull(cache.get("m", "a", "en", 0))
        assertEquals(entry, cache.get("m", "c", "en", 0))
    }

    @Test
    fun `evictModel drops only that model`() {
        val cache = PhraseCache()
        val entry = PhraseCache.Entry(floatArrayOf(0f), 44_100)
        cache.put("m1", "a", "en", 0, entry)
        cache.put("m2", "a", "en", 0, entry)
        cache.evictModel("m1")
        assertNull(cache.get("m1", "a", "en", 0))
        assertEquals(entry, cache.get("m2", "a", "en", 0))
    }

    @Test
    fun `re-put updates in place without growth`() {
        val cache = PhraseCache()
        val e1 = PhraseCache.Entry(floatArrayOf(0f), 44_100)
        val e2 = PhraseCache.Entry(floatArrayOf(1f, 2f), 44_100)
        cache.put("m", "a", "en", 0, e1)
        cache.put("m", "a", "en", 0, e2)
        assertEquals(e2, cache.get("m", "a", "en", 0))
        assertEquals(e2.samples.size * 4L, cache.totalCachedBytes.toLong())
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class RoutingTtsEngineTest {
    private class RecordingEngine : TtsEngine {
        var warmed: String? = null
        val spoken = mutableListOf<Pair<String, String>>()
        var released = false
        var result = true
        override suspend fun warmUp(language: String) {
            warmed = language
        }
        override suspend fun speak(text: String, language: String): Boolean {
            spoken += text to language
            return result
        }
        override fun release() {
            released = true
        }
    }

    private class FakeLocalEngine : SupersessionAwareLocalTts {
        var result = LocalSpeakOutcome.PLAYED
        var throwOnSpeak: Exception? = null
        val spoken = mutableListOf<Pair<String, String>>()
        override suspend fun speak(text: String, language: String): Boolean = when (speakOrSuperseded(text, language)) {
            LocalSpeakOutcome.PLAYED -> true
            else -> false
        }
        override suspend fun speakOrSuperseded(text: String, language: String): LocalSpeakOutcome {
            throwOnSpeak?.let { throw it }
            spoken += text to language
            return result
        }
        override fun interrupt() {}
        override fun release() {}
        override suspend fun warmUp(language: String) {}
        override fun prefill(texts: List<String>, language: String) {}
    }

    private class FakeModelOwner(val local: SupersessionAwareLocalTts?) : LocalModelOwner {
        override fun loadedEngine(): SupersessionAwareLocalTts? = local
        override val currentState: TtsModelState get() = if (local == null) TtsModelState.Absent else TtsModelState.Loaded
        override suspend fun ensureLoaded(): SupersessionAwareLocalTts? = local
        override fun release() {}
        override suspend fun delete() {}
    }

    private fun engine(
        system: RecordingEngine,
        local: FakeLocalEngine?,
        scope: CoroutineScope,
        modelsReady: Boolean = true,
    ): RoutingTtsEngine = RoutingTtsEngine(
        systemEngine = system,
        modelController = FakeModelOwner(local),
        localEngineFactory = { local },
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
    fun `superseded local job does not fall back`() = runTest {
        val system = RecordingEngine()
        val local = FakeLocalEngine().apply { result = LocalSpeakOutcome.SUPERSEDED }
        val routing = engine(system, local, backgroundScope)
        assertFalse(routing.speak("Paused.", "en"))
        assertTrue(system.spoken.isEmpty())
    }

    @Test
    fun `release releases the system engine`() = runTest {
        val system = RecordingEngine()
        val routing = engine(system, null, backgroundScope)
        routing.release()
        assertTrue(system.released)
    }
}
