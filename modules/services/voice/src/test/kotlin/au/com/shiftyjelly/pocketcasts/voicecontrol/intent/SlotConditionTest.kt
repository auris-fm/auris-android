package au.com.shiftyjelly.pocketcasts.voicecontrol.intent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The condition rule: a WHEN-trigger defers the call, with the shared exemptions (politeness
 * phrases, seek targets after "to"/"back to"/"the part", the sleep delay that IS the slot, and
 * the queue "after this one" placement).
 */
class SlotConditionTest {

    private fun extract(tool: String, action: String, utterance: String) =
        SlotExtractor.extract(tool = tool, action = action, utterance = utterance)

    // Conditions defer, with or without an amount.
    @Test
    fun conditionBeforeAmount_defers() {
        assertNull(extract("playback", "seek_relative", "when this ends rewind ten seconds"))
    }

    @Test
    fun conditionAfterAmount_defers() {
        assertNull(extract("playback", "seek_relative", "rewind ten seconds when the ad starts"))
    }

    @Test
    fun delayedSeek_defersInsteadOfAbsorbingTheDelay() {
        // "in five minutes" must not become +330.
        assertNull(extract("playback", "seek_relative", "in five minutes skip thirty seconds"))
    }

    @Test
    fun conditionWithoutAmount_defers() {
        assertNull(extract("playback", "seek_relative", "when this ends, rewind"))
    }

    // Seek targets: "to when ..." names the position, not a trigger.
    @Test
    fun seekTargetToWhen_isNotACondition() {
        val r = extract("playback", "seek_relative", "jump to when they talk about taxes")
        assertNotNull(r)
        assertNull(r!!.params["delta_seconds"])
    }

    @Test
    fun seekTargetBackToWhen_isNotACondition() {
        val r = extract("playback", "seek_relative", "go back to when they said hello")
        assertNotNull(r)
        assertNull(r!!.params["delta_seconds"])
    }

    // Politeness phrases are not conditions.
    @Test
    fun politeIfYouCan_isNotACondition() {
        val r = extract("playback", "seek_relative", "skip, if you can, thirty seconds")
        assertNotNull(r)
        assertEquals(30, r!!.params["delta_seconds"])
    }

    @Test
    fun politeWhenYouGetAChance_isNotACondition() {
        val r = extract("playback", "seek_relative", "when you get a chance, skip thirty seconds")
        assertNotNull(r)
        assertEquals(30, r!!.params["delta_seconds"])
    }

    @Test
    fun politeIfThatsOkaySleep_stillSetsTheTimer() {
        val r = extract("sleep", "set", "if that's okay, set a sleep timer for ten minutes")
        assertNotNull(r)
        assertEquals(10, r!!.params["minutes"])
    }

    // The sleep delay IS the slot.
    @Test
    fun sleepDelayIsTheSlot() {
        val r = extract("sleep", "set", "set a sleep timer in five minutes")
        assertNotNull(r)
        assertEquals(5, r!!.params["minutes"])
    }

    @Test
    fun pauseDelayIsACondition() {
        assertNull(extract("playback", "pause", "pause in five minutes"))
    }

    // Queue placement: "after this one" is the position, not a trigger.
    @Test
    fun queueAfterThisOne_isPlacement() {
        // The episode title is quoted (that is how the repair reads a title); "after this one"
        // is the placement, not a trigger.
        val r = extract("queue", "add_top", "play \"The Daily\" after this one")
        assertNotNull(r)
        assertEquals("The Daily", r!!.params["episode"])
    }

    @Test
    fun skipAfterThisChapter_isACondition() {
        assertNull(extract("playback", "seek_relative", "skip ahead after this chapter ends"))
    }

    // "where" and repetition words are not conditions.
    @Test
    fun whereClause_isNotACondition() {
        val r = extract("playback", "seek_relative", "skip to where they compare the two studies")
        assertNotNull(r)
    }

    @Test
    fun onceMore_isNotACondition() {
        val r = extract("playback", "seek_relative", "skip back ten seconds once more")
        assertNotNull(r)
        assertEquals(-10, r!!.params["delta_seconds"])
    }

    // Three phrases iOS got wrong that are not in the 101-case fixture (expected values are
    // the Python reference at e44cb479): pronouns aren't names, the queue fill is anchored at
    // the start, and a minute mark with a bare sub-number is seconds.
    @Test
    fun pronounQueuePlacement_isASlotFailure() {
        assertNull(extract("queue", "add_top", "play this after this one"))
        assertNull(extract("queue", "add_top", "play it after this episode"))
    }

    @Test
    fun queueFillIsStartAnchored() {
        assertNull(extract("queue", "add_top", "next play the daily after this one"))
        assertNull(extract("queue", "add_top", "can you play the daily after this one"))
    }

    @Test
    fun minuteMarkWithBareSeconds() {
        val r = extract("playback", "seek_to", "go to the ten minutes thirty seconds mark")
        assertNotNull(r)
        assertEquals(630.0, (r!!.params["position_seconds"] as Number).toDouble(), 0.0)
    }

    @Test
    fun percentSignAlternativeTakesTheLast() {
        val r = extract("volume", "set_volume", "volume 40% or 50%")
        assertNotNull(r)
        assertEquals(50.0, (r!!.params["volume"] as Number).toDouble(), 0.0)
        val plain = extract("volume", "set_volume", "set the volume to 40")
        assertEquals(40.0, (plain!!.params["volume"] as Number).toDouble(), 0.0)
    }

    // A number that counts things states no seek amount: "rewind two chapters" and "skip
    // ahead two episodes" stay direction-only seeks, not ±2 seconds.
    @Test
    fun countingNounsAreNotSeekAmounts() {
        val back = extract("playback", "seek_relative", "rewind two chapters")
        assertNotNull(back)
        assertEquals("backward", back!!.params["direction"])
        assertNull(back.params["delta_seconds"])
        val ahead = extract("playback", "seek_relative", "skip ahead two episodes")
        assertEquals("forward", ahead!!.params["direction"])
        assertNull(ahead.params["delta_seconds"])
        val plain = extract("playback", "seek_relative", "skip ten or fifteen")
        assertEquals(15.0, (plain!!.params["delta_seconds"] as Number).toDouble(), 0.0)
        val minutes = extract("playback", "seek_relative", "rewind two minutes")
        assertEquals(-120.0, (minutes!!.params["delta_seconds"] as Number).toDouble(), 0.0)
    }

    // Bookmark: add takes no title and runs with empty params; rename needs both quoted spans.
    @Test
    fun bookmarkAddRunsEmptyAndRenameNeedsTitle() {
        val add = extract("bookmark", "add", "bookmark this")
        assertNotNull(add)
        assertTrue(add!!.params.isEmpty())
        assertNull(extract("bookmark", "rename", "rename 'Intro'"))
        val rename = extract("bookmark", "rename", "rename 'Intro' to 'Key point'")
        assertEquals("Intro", rename!!.params["ref"])
        assertEquals("Key point", rename.params["title"])
    }

    @Test
    fun correctionsAfterCompoundDurations() {
        val a = extract("playback", "seek_relative", "skip a minute and a half, no, thirty seconds")
        assertEquals(30.0, (a!!.params["delta_seconds"] as Number).toDouble(), 0.0)
        val b = extract("playback", "seek_relative", "go back a minute and a half, sorry, two minutes")
        assertEquals(-120.0, (b!!.params["delta_seconds"] as Number).toDouble(), 0.0)
    }
}
