package au.com.shiftyjelly.pocketcasts.voicecontrol.intent.lfm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LfmTokenSpanTest {
    @Test
    fun lastMatchOfUserTokensIsPreferred() {
        val prompt = intArrayOf(1, 2, 10, 11, 3, 10, 11, 4)
        val user = intArrayOf(10, 11)
        assertEquals(5 to 6, LfmTokenSpan.lastUserTokenSpan(prompt, user))
    }

    // A prompt that does not contain the user tokens is a sample training never
    // saw: no span exists, so the caller defers instead of pooling over a made-up window.
    @Test
    fun missingContiguousMatch_throwsRatherThanGuessingAWindow() {
        val prompt = IntArray(80) { it }
        val user = intArrayOf(900, 901) // not present
        val error = assertThrows(IllegalArgumentException::class.java) {
            LfmTokenSpan.lastUserTokenSpan(prompt, user)
        }
        assertTrue(error.message!!.contains("user utterance tokens"))
    }
}
