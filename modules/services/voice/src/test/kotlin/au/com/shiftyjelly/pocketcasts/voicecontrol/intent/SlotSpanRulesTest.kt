package au.com.shiftyjelly.pocketcasts.voicecontrol.intent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The rule cases the amount-span rework must satisfy. Red first: each asserts the output the
 * shared rules demand, against the parsed amount spans — not the transcript-string rewrite.
 */
class SlotSpanRulesTest {

    private fun extract(tool: String, action: String, utterance: String) =
        SlotExtractor.extract(tool = tool, action = action, utterance = utterance)

    // A.1 — word boundaries: no amount inside "listen"/"done"/"honestly".
    @Test
    fun correction_ignoresQuantityHiddenInsideOtherWords() {
        val r = extract("playback", "seek_relative", "listen, go back ten, no, twenty seconds")
        assertNotNull(r)
        assertEquals(-20, r!!.params["delta_seconds"])
    }

    @Test
    fun correction_afterClauseWord_stillFindsTheRightAmount() {
        val r = extract("playback", "seek_relative", "I'm done, rewind thirty, no, forty seconds")
        assertNotNull(r)
        assertEquals(-40, r!!.params["delta_seconds"])
    }

    // A.2 — decimals survive alternatives.
    @Test
    fun alternatives_keepDecimalAmount() {
        // Last stated amount wins: "1.5 or 2" names 2 as the value.
        val r = extract("effects", "set_speed", "set speed to 1.5 or 2")
        assertNotNull(r)
        assertEquals(2.0, r!!.params["speed"])
    }

    @Test
    fun alternatives_decimalWithUnit_keepsDecimalSeconds() {
        val r = extract("playback", "seek_relative", "skip 1.5 or 2 minutes")
        assertNotNull(r)
        assertEquals(120, r!!.params["delta_seconds"])
    }

    @Test
    fun alternatives_decimalDelta_neverCollapsesToZero() {
        val r = extract("effects", "adjust_speed", "speed up by 0.25 or 0.5")
        assertNotNull(r)
        assertEquals(0.5, r!!.params["delta"])
    }

    // A.3 — "or" between a unitful and a bare amount keeps the unit on the last amount.
    @Test
    fun alternatives_bareLastAmount_borrowsTheStatedUnit() {
        val r = extract("playback", "seek_relative", "skip ten seconds or twenty")
        assertNotNull(r)
        assertEquals(20, r!!.params["delta_seconds"])
    }

    // A.4 — mixed units follow the LAST amount's unit.
    @Test
    fun alternatives_mixedUnits_lastAmountOwnsTheUnit() {
        val r = extract("playback", "seek_relative", "skip thirty seconds or a minute")
        assertNotNull(r)
        assertEquals(60, r!!.params["delta_seconds"])
    }

    @Test
    fun alternatives_mixedUnitsCompound_lastCompoundWins() {
        val r = extract("playback", "seek_relative", "go back one minute thirty seconds or two minutes")
        assertNotNull(r)
        assertEquals(-120, r!!.params["delta_seconds"])
    }

    // A.5 — decimal corrections are kept.
    @Test
    fun correction_keepsDecimalRestatement() {
        val r = extract("effects", "set_speed", "set speed to 1.25, no, 1.5")
        assertNotNull(r)
        assertEquals(1.5, r!!.params["speed"])
    }

    @Test
    fun correction_decimalDelta_keepsTheRestatedDecimal() {
        val r = extract("effects", "adjust_speed", "speed up by 0.5, no, 0.25")
        assertNotNull(r)
        assertEquals(0.25, r!!.params["delta"])
    }

    // A.6 — "chapter 3.5" is not an index.
    @Test
    fun chapterDecimalIndex_fails() {
        assertNull(extract("chapter", "by_index", "play chapter 3.5"))
    }

    // Merlin's rule — a bare number on a seek is seconds.
    @Test
    fun seekBareNumber_isSeconds() {
        val r = extract("playback", "seek_relative", "skip ten")
        assertNotNull(r)
        assertEquals(10, r!!.params["delta_seconds"])
    }

    @Test
    fun seekBareNumberAlternatives_lastWinsAsSeconds() {
        val r = extract("playback", "seek_relative", "skip ten or fifteen")
        assertNotNull(r)
        assertEquals(15, r!!.params["delta_seconds"])
    }
}
