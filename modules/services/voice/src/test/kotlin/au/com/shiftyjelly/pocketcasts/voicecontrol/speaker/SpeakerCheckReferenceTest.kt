package au.com.shiftyjelly.pocketcasts.voicecontrol.speaker

import au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.SpeakerCheckReference.Decision
import au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.SpeakerCheckReference.Outcome
import java.util.UUID
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The same-speaker check's reference rules, pinned from the recognition-pipeline spec's
 * "Same-speaker check during grace": the opener's embedding is the reference for ONE grace
 * period; a bare opener stays pending until 1.2 s of joined speech; a frozen reference never
 * moves once set; a new grace never sees the previous reference; privacy closure drops it.
 */
class SpeakerCheckReferenceTest {

    private val opener = UUID.randomUUID()
    private val followUp = UUID.randomUUID()

    private fun ref(): SpeakerCheckReference = SpeakerCheckReference(threshold = 0.3f)

    @Test
    fun `a wake positive utterance opens the reference from its complete segment`() = runTest {
        val r = ref()
        r.onOpener(opener, embedding = floatArrayOf(1f), speechSeconds = 2f)
        assertTrue("an opener with 1.2 s or more is a set reference", r.hasReference)
    }

    @Test
    fun `a bare opener is pending and follow ups are accepted unchecked while it stays short`() = runTest {
        val r = ref()
        r.onOpener(opener, embedding = null, speechSeconds = 0.4f)
        assertFalse("a bare opener holds no reference yet", r.hasReference)
        val d = r.check(followUp, score = 0.9f, speechSeconds = 1.5f)
        assertEquals("a follow-up while pending proceeds unchecked", Decision.TooShort, d.decision)
    }

    @Test
    fun `follow up audio is appended until the joined audio holds 1dot2 s then one embedding freezes the reference`() = runTest {
        val r = ref()
        r.onOpener(opener, embedding = null, speechSeconds = 0.4f)
        val appended = mutableListOf<FloatArray>()
        var decided = r.onFollowUpAudioWhilePending(followUp, embedding = floatArrayOf(0.5f), speechSeconds = 0.5f, onJoined = { seg, emb ->
            appended.add(seg)
        })
        assertFalse("0.9 s joined is still short", decided)
        decided = r.onFollowUpAudioWhilePending(followUp, embedding = floatArrayOf(0.5f), speechSeconds = 0.4f, onJoined = { _, _ -> })
        assertTrue("1.3 s joined freezes the reference", decided)
        assertTrue(r.hasReference)
    }

    @Test
    fun `an accepted follow up does not move a frozen reference`() = runTest {
        val r = ref()
        r.onOpener(opener, embedding = floatArrayOf(1f), speechSeconds = 2f)
        val before = r.referenceEmbedding
        r.acceptCheckedFollowUp(followUp)
        assertEquals("a stranger who passes once must not pull the reference", before, r.referenceEmbedding)
    }

    @Test
    fun `a wake positive utterance during grace replaces the reference under the same rules`() = runTest {
        val r = ref()
        r.onOpener(opener, embedding = floatArrayOf(1f), speechSeconds = 2f)
        val second = UUID.randomUUID()
        r.onOpener(second, embedding = floatArrayOf(0f), speechSeconds = 1.5f)
        assertEquals("the new opener's embedding IS the reference", floatArrayOf(0f).toList(), r.referenceEmbedding?.toList())
    }

    @Test
    fun `a bare wake during grace makes the reference pending again`() = runTest {
        val r = ref()
        r.onOpener(opener, embedding = floatArrayOf(1f), speechSeconds = 2f)
        val second = UUID.randomUUID()
        r.onOpener(second, embedding = null, speechSeconds = 0.3f)
        assertFalse("a bare wake re-opens the pending rule", r.hasReference)
    }

    @Test
    fun `grace end and privacy closure drop the reference and a new grace never sees it`() = runTest {
        val r = ref()
        r.onOpener(opener, embedding = floatArrayOf(1f), speechSeconds = 2f)
        r.onGraceEnded()
        assertFalse(r.hasReference)
        assertNull(r.referenceEmbedding)
        r.onPrivacyClosure()
        assertFalse(r.hasReference)
    }

    @Test
    fun `the decision bands follow the spec`() = runTest {
        val r = ref()
        r.onOpener(opener, embedding = floatArrayOf(1f), speechSeconds = 2f)
        assertEquals(Decision.Same, r.check(followUp, score = 0.3f, speechSeconds = 1.3f).decision)
        assertEquals(Decision.Same, r.check(followUp, score = 0.9f, speechSeconds = 1.3f).decision)
        assertEquals(Decision.Different, r.check(followUp, score = 0.29f, speechSeconds = 1.3f).decision)
        assertEquals(Decision.TooShort, r.check(followUp, score = 0.9f, speechSeconds = 1.19f).decision)
    }

    @Test
    fun `a check error or missed deadline lets the utterance proceed`() = runTest {
        val r = ref()
        r.onOpener(opener, embedding = floatArrayOf(1f), speechSeconds = 2f)
        val d: Outcome = r.check(followUp, score = null, speechSeconds = 1.3f)
        assertEquals(Decision.Error, d.decision)
        assertTrue("an error must not drop the wearer's command", d.proceeds)
    }

    @Test
    fun `a different speaker drop does not extend grace and the earlier deadline stands`() = runTest {
        val r = ref()
        r.onOpener(opener, embedding = floatArrayOf(1f), speechSeconds = 2f)
        val d = r.check(followUp, score = 0.1f, speechSeconds = 1.3f)
        assertEquals(Decision.Different, d.decision)
        assertFalse("a drop must not proceed", d.proceeds)
        assertFalse("a drop must not reset the timer", d.resetsGraceTimer)
    }
}
