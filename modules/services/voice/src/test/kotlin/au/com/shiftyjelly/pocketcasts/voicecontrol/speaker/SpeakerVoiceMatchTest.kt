package au.com.shiftyjelly.pocketcasts.voicecontrol.speaker

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The score is the cosine similarity of two embeddings (recognition-pipeline spec). */
class SpeakerVoiceMatchTest {

    private class FakeSource(var embedding: FloatArray?) : SpeakerVoiceMatch.Source {
        val embedded = mutableListOf<FloatArray>()
        override suspend fun embed(samples: FloatArray, sampleRateHz: Int): FloatArray? {
            embedded.add(samples)
            return embedding
        }
    }

    @Test
    fun `cosine of identical embeddings is 1 and of opposite is minus 1`() {
        assertEquals(1f, SpeakerVoiceMatch.cosine(floatArrayOf(1f, 0f), floatArrayOf(1f, 0f)), 1e-6f)
        assertEquals(-1f, SpeakerVoiceMatch.cosine(floatArrayOf(1f, 0f), floatArrayOf(-1f, 0f)), 1e-6f)
        assertEquals(0f, SpeakerVoiceMatch.cosine(floatArrayOf(1f, 0f), floatArrayOf(0f, 1f)), 1e-6f)
    }

    @Test
    fun `the score is the cosine of the reference and the follow up embedding`() = runTest {
        val source = FakeSource(floatArrayOf(1f, 0f))
        val match = SpeakerVoiceMatch(source = source, reference = { floatArrayOf(1f, 0f) })
        assertEquals(1f, match.score(FloatArray(16_000), 16_000)!!, 1e-6f)
        assertEquals("the follow-up's own audio is what is embedded", 16_000, source.embedded.single().size)
    }

    @Test
    fun `a source with no model produces no score and the utterance proceeds`() = runTest {
        val match = SpeakerVoiceMatch(source = FakeSource(null), reference = { floatArrayOf(1f) })
        assertNull(match.score(FloatArray(16_000), 16_000))
    }

    @Test
    fun `a dimension mismatch between reference and candidate is no score`() = runTest {
        val match = SpeakerVoiceMatch(source = FakeSource(floatArrayOf(1f, 0f)), reference = { floatArrayOf(1f) })
        assertNull("a mismatched model is an error, not a low score", match.score(FloatArray(16_000), 16_000))
    }
}
