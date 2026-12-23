package au.com.shiftyjelly.pocketcasts.voicecontrol.speaker

import au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.SpeakerCheckReference.Decision
import au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.SpeakerCheckReference.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The same-speaker check's reference rules, pinned from the recognition-pipeline spec's
 * "Same-speaker check during grace": the opener's embedding is the reference for ONE grace
 * period; a bare opener stays pending until 1.2 s of JOINED speech and the reference is
 * then ONE embedding over that joined audio; a frozen reference never moves once set;
 * no embedding means no reference, never frozen on nothing; a new grace never sees the
 * previous reference; privacy closure and grace end each drop it.
 */
class SpeakerCheckReferenceTest {

    private fun ref(): SpeakerCheckReference = SpeakerCheckReference(threshold = 0.3f)

    private fun settlePending(r: SpeakerCheckReference, embedding: FloatArray?) {
        r.freezeFromJoinedAudio(embedding)
    }

    @Test
    fun `a wake positive utterance opens the reference from its complete segment`() {
        val r = ref()
        r.onOpener(embedding = floatArrayOf(1f), speechSeconds = 2f, audio = FloatArray(32_000))
        assertTrue("an opener with 1.2 s or more is a set reference", r.hasReference)
    }

    @Test
    fun `a bare opener is pending and follow ups proceed unchecked while it stays short`() {
        val r = ref()
        r.onOpener(embedding = null, speechSeconds = 0.4f, audio = FloatArray(6_400))
        assertFalse("a bare opener holds no reference yet", r.hasReference)
        assertTrue("the bare opener is pending", r.isPending)
        val d = r.check(score = 0.9f, speechSeconds = 1.5f)
        assertEquals("a follow-up while pending proceeds as a same speaker, unchecked", Decision.Same, d.decision)
        assertTrue(d.proceeds)
    }

    @Test
    fun `follow up audio joins the pending audio until it holds 1dot2 s then ONE embedding over the JOINED audio freezes the reference`() {
        val r = ref()
        r.onOpener(embedding = null, speechSeconds = 0.4f, audio = floatArrayOf(1f, 2f))
        r.followUpAppendedWhilePending(speechSeconds = 0.5f, audio = floatArrayOf(3f))
        assertFalse("0.9 s joined is still short", r.isReadyForJoinedEmbedding)
        r.followUpAppendedWhilePending(speechSeconds = 0.4f, audio = floatArrayOf(4f, 5f))
        assertTrue("1.3 s joined is ready for the embedding pass", r.isReadyForJoinedEmbedding)
        assertEquals("joined speech seconds are the opener's plus every follow-up's", 1.3f, r.joinedSpeechSeconds!!, 1e-6f)
        assertEquals(
            "the pass runs over the opener's and the follow-ups' audio together",
            listOf(1f, 2f, 3f, 4f, 5f),
            r.joinedAudioForEmbedding()!!.toList(),
        )
        settlePending(r, floatArrayOf(9f))
        assertTrue(r.hasReference)
        r.followUpAppendedWhilePending(speechSeconds = 5f, audio = floatArrayOf(7f))
        assertNull("the pending phase is over: nothing more joins", r.joinedSpeechSeconds)
    }

    @Test
    fun `a stranger following a bare opener does not become the reference`() {
        val r = ref()
        r.onOpener(embedding = null, speechSeconds = 0.4f, audio = FloatArray(6_400))
        r.followUpAppendedWhilePending(speechSeconds = 1.5f, audio = FloatArray(24_000))
        settlePending(r, null)
        assertFalse("a failed joined embedding leaves NO reference, not the stranger's voice", r.hasReference)
        assertEquals(
            "every check with no reference answers error, which proceeds",
            Decision.Error,
            r.check(score = 0.9f, speechSeconds = 1.5f).decision,
        )
    }

    @Test
    fun `an opener with enough speech but a failed embedding stays empty`() {
        val r = ref()
        r.onOpener(embedding = null, speechSeconds = 2f, audio = FloatArray(32_000))
        assertFalse("an embedding that came from nothing is not a reference", r.hasReference)
        assertFalse("it is not pending either: there is nothing to join", r.isPending)
        assertEquals(Decision.Error, r.check(score = 0.9f, speechSeconds = 1.5f).decision)
    }

    @Test
    fun `a failed joined embedding leaves the reference empty and checks answer error`() {
        val r = ref()
        r.onOpener(embedding = null, speechSeconds = 0.4f, audio = FloatArray(6_400))
        r.followUpAppendedWhilePending(speechSeconds = 1.5f, audio = FloatArray(24_000))
        settlePending(r, null)
        assertFalse(r.hasReference)
        assertEquals(Decision.Error, r.check(score = 0.9f, speechSeconds = 1.5f).decision)
    }

    @Test
    fun `an accepted follow up does not move a frozen reference`() {
        val r = ref()
        r.onOpener(embedding = floatArrayOf(1f), speechSeconds = 2f, audio = FloatArray(32_000))
        r.followUpAppendedWhilePending(speechSeconds = 1.5f, audio = FloatArray(24_000))
        assertFalse("a frozen reference does not accept pending audio", r.isPending)
        assertNull(r.joinedSpeechSeconds)
        assertTrue("the reference stands exactly as the opener left it", r.hasReference)
    }

    @Test
    fun `a wake positive utterance during grace replaces the reference under the same rules`() {
        val r = ref()
        r.onOpener(embedding = floatArrayOf(1f), speechSeconds = 2f, audio = FloatArray(32_000))
        r.onOpener(embedding = floatArrayOf(0f), speechSeconds = 1.5f, audio = FloatArray(24_000))
        assertTrue("the new opener's embedding IS the reference", r.hasReference)
    }

    @Test
    fun `a bare wake during grace makes the reference pending again`() {
        val r = ref()
        r.onOpener(embedding = floatArrayOf(1f), speechSeconds = 2f, audio = FloatArray(32_000))
        r.onOpener(embedding = null, speechSeconds = 0.3f, audio = FloatArray(4_800))
        assertFalse("a bare wake re-opens the pending rule", r.hasReference)
        assertTrue(r.isPending)
    }

    @Test
    fun `grace end drops a set reference and a new grace never sees it`() {
        val r = ref()
        r.onOpener(embedding = floatArrayOf(1f), speechSeconds = 2f, audio = FloatArray(32_000))
        r.onGraceEnded()
        assertFalse(r.hasReference)
        assertFalse(r.isPending)
        r.onOpener(embedding = null, speechSeconds = 0.4f, audio = FloatArray(6_400))
        assertEquals("a new grace starts its own pending count from zero", 0.4f, r.joinedSpeechSeconds!!, 1e-6f)
    }

    @Test
    fun `privacy closure drops a set reference`() {
        val r = ref()
        r.onOpener(embedding = floatArrayOf(1f), speechSeconds = 2f, audio = FloatArray(32_000))
        r.onPrivacyClosure()
        assertFalse(r.hasReference)
        assertFalse(r.isPending)
    }

    @Test
    fun `the decision bands follow the spec`() {
        val r = ref()
        r.onOpener(embedding = floatArrayOf(1f), speechSeconds = 2f, audio = FloatArray(32_000))
        assertEquals(Decision.Same, r.check(score = 0.3f, speechSeconds = 1.3f).decision)
        assertEquals(Decision.Same, r.check(score = 0.9f, speechSeconds = 1.3f).decision)
        assertEquals(Decision.Different, r.check(score = 0.29f, speechSeconds = 1.3f).decision)
        assertEquals(Decision.TooShort, r.check(score = 0.9f, speechSeconds = 1.19f).decision)
    }

    @Test
    fun `a check error or missed deadline lets the utterance proceed`() {
        val r = ref()
        r.onOpener(embedding = floatArrayOf(1f), speechSeconds = 2f, audio = FloatArray(32_000))
        val d: Outcome = r.check(score = null, speechSeconds = 1.3f)
        assertEquals(Decision.Error, d.decision)
        assertTrue("an error must not drop the wearer's command", d.proceeds)
    }

    @Test
    fun `a different speaker drop does not extend grace and the earlier deadline stands`() {
        val r = ref()
        r.onOpener(embedding = floatArrayOf(1f), speechSeconds = 2f, audio = FloatArray(32_000))
        val d = r.check(score = 0.1f, speechSeconds = 1.3f)
        assertEquals(Decision.Different, d.decision)
        assertFalse("a drop must not proceed", d.proceeds)
        assertFalse("a drop must not reset the timer", d.resetsGraceTimer)
    }
}
