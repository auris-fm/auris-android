package au.com.shiftyjelly.pocketcasts.voicecontrol.dialog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pending answer phrases table (voice-intents.md > Multi-Turn and Confirmation): the check runs
 * on the English routing text, normalised (lowercase, trim, remove punctuation), and must match the
 * WHOLE utterance exactly. Both apps use this table unchanged.
 */
class PendingAnswerPhrasesTest {

    @Test
    fun `every affirmation, refusal and cancellation phrase is recognised`() {
        val all = listOf(
            // Affirmation
            "yes", "yeah", "yep", "sure", "ok", "okay", "confirm", "go ahead", "do it",
            // Refusal
            "no", "nope", "don't", "do not",
            // Cancellation
            "cancel", "stop", "never mind", "forget it", "start over",
        )
        all.forEach { phrase ->
            assertTrue("'$phrase' must be a pending answer phrase", PendingAnswerPhrases.isPendingAnswerPhrase(phrase))
        }
    }

    @Test
    fun `capitalisation, surrounding space and punctuation are normalised away`() {
        assertTrue(PendingAnswerPhrases.isPendingAnswerPhrase("  Yes!  "))
        assertTrue(PendingAnswerPhrases.isPendingAnswerPhrase("OK."))
        assertTrue(PendingAnswerPhrases.isPendingAnswerPhrase("Go ahead."))
        assertTrue(PendingAnswerPhrases.isPendingAnswerPhrase("Don't."))
        assertTrue(PendingAnswerPhrases.isPendingAnswerPhrase("never mind?"))
    }

    @Test
    fun `the match is whole-utterance, never a substring`() {
        assertFalse("'yes' inside a sentence is not an affirmation", PendingAnswerPhrases.isPendingAnswerPhrase("yes please play jazz"))
        assertFalse("'okay' inside a sentence is not an affirmation", PendingAnswerPhrases.isPendingAnswerPhrase("that's okay but what else"))
        assertFalse("'stop' inside a sentence is not a cancellation", PendingAnswerPhrases.isPendingAnswerPhrase("stop the timer"))
    }

    @Test
    fun `normalize lowercases, trims, and removes punctuation`() {
        assertEquals("go ahead", PendingAnswerPhrases.normalize("  Go, AHEAD!  "))
        assertEquals("dont", PendingAnswerPhrases.normalize("Don't!"))
    }
}
