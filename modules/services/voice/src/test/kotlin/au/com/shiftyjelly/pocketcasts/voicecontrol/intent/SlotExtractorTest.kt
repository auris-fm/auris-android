package au.com.shiftyjelly.pocketcasts.voicecontrol.intent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SlotExtractorTest {
    @Test
    fun collapseRepetition_collapsesRepeatedSuffix() {
        assertEquals(
            "the turning point",
            SlotExtractor.collapseRepetition("the turning point the turning point"),
        )
    }

    @Test
    fun extract_seekRelativeFromMinuteUtterance_yieldsSignedDelta() {
        // The transcript alone supplies the slot: an amount carries its direction in the sign,
        // so no separate direction field is filled.
        val extracted = SlotExtractor.extract(
            tool = "playback",
            action = "seek_relative",
            utterance = "Could you just go back a minute, please?",
        )
        assertNotNull(extracted)
        assertEquals("playback", extracted!!.name)
        assertEquals("seek_relative", extracted.action)
        assertEquals(-60, extracted.params["delta_seconds"])
        assertNull(extracted.params["direction"])
    }

    @Test
    fun extract_noMatch_returnsNull() {
        // no_match never reaches extraction; a tool of no_match produces no call at all.
        assertNull(SlotExtractor.extract(tool = "no_match", action = "", utterance = "hello there"))
    }

    @Test
    fun extract_neverChangesClassifierToolAndAction() {
        // (tool, action) comes from the classifier; extraction fills slots only.
        val extracted = SlotExtractor.extract(
            tool = "volume",
            action = "set_volume",
            utterance = "set volume to 50",
        )
        assertNotNull(extracted)
        assertEquals("volume", extracted!!.name)
        assertEquals("set_volume", extracted.action)
        assertEquals(50, extracted.params["volume"])
    }

    @Test
    fun extract_seekRelative_directionOnly_noDefaultDelta() {
        // Direction stated without an amount: do NOT invent ±30.
        val r = SlotExtractor.extract(
            tool = "playback",
            action = "seek_relative",
            utterance = "go back",
        )
        assertEquals("backward", r!!.params["direction"])
        assertTrue("delta should not be filled when direction is present", r.params["delta_seconds"] == null)
    }

    @Test
    fun extract_seekRelative_bareSkip_dropsToEmptyParams() {
        // "skip" states no amount and no direction: nothing to extract.
        val r = SlotExtractor.extract(
            tool = "playback",
            action = "seek_relative",
            utterance = "skip",
        )
        assertTrue("params should be empty when nothing is stated", r!!.params.isEmpty())
    }

    @Test
    fun extract_seekRelative_outOfRange_returnsNull() {
        // Fixture: "jump back ninety minutes" → null (slot failure → cloud defer).
        val r = SlotExtractor.extract(
            tool = "playback",
            action = "seek_relative",
            utterance = "jump back ninety minutes",
        )
        assertNull("out-of-range amount should return null (no repaired call)", r)
    }

    // -- shared relative-seek repair semantics --

    @Test
    fun extract_statedAmount_takesDirectionFromWording() {
        // Fixture: "rewind fifteen seconds" → -15 — the direction words sign the stated amount.
        val r = SlotExtractor.extract(
            tool = "playback",
            action = "seek_relative",
            utterance = "rewind fifteen seconds",
        )
        assertEquals(-15, r!!.params["delta_seconds"])
    }

    @Test
    fun extract_correctsMagnitude_fromAmountWords() {
        // Case: "jump four minutes" → 240.
        val r = SlotExtractor.extract(
            tool = "playback",
            action = "seek_relative",
            utterance = "jump four minutes",
        )
        assertEquals(240, r!!.params["delta_seconds"])
    }

    // ---- Shared adjust-delta extraction fixtures (recognition-pipeline.md "Slot extraction").
    // (tool, utterance, expected extracted delta or null)
    // The contract: adjust delta is signed and non-zero. Missing or zero is extracted only
    // from what the utterance states; no stated direction is a slot failure, never a guessed
    // sign. Expected null = the mapper refuses the extracted call.

    @Test
    fun `stated-amount ceiling does not reject tools that take no delta`() {
        // The spoken-amount ceiling applies only to actions that accept `delta`. These three
        // commands state amounts over the speed bound (4.5) but carry no delta param, so the
        // ceiling must not refuse them.

        // seek_relative states seconds: 30 far exceeds 4.5, but it is a delta_seconds tool.
        val seek = SlotExtractor.extract(
            tool = "playback",
            action = "seek_relative",
            utterance = "go back 30 seconds",
        )
        assertNotNull("seek_relative with 30 seconds must extract", seek)
        assertEquals(-30, seek!!.params["delta_seconds"])

        // sleep add_time states minutes: 20 far exceeds 4.5, but sleep takes `minutes`.
        val sleep = SlotExtractor.extract(
            tool = "sleep",
            action = "add_time",
            utterance = "extend the sleep timer by 20 minutes",
        )
        assertNotNull("sleep add_time with 20 minutes must extract", sleep)
        assertEquals(20, sleep!!.params["minutes"])

        // effects set_speed states a level: 5 exceeds 4.5, but set_speed takes `speed`, not `delta`.
        val speed = SlotExtractor.extract(
            tool = "effects",
            action = "set_speed",
            utterance = "set the speed to 5x",
        )
        assertNotNull("set_speed with 5 must extract", speed)
        assertEquals(5.0, (speed!!.params["speed"] as? Number)?.toDouble()!!, 0.0)
    }

    @Test
    fun `stated-amount ceiling still rejects adjust commands over the bound`() {
        // The same utterance shapes on actions that DO take delta keep the refusal.
        val volume = SlotExtractor.extract(
            tool = "volume",
            action = "adjust_volume",
            utterance = "change the volume by 500",
        )
        assertNull("oversized stated amount on a delta action still refuses", volume)
    }

    private fun extractAdjust(tool: String, utterance: String): ToolCall? {
        val action = if (tool == "volume") "adjust_volume" else "adjust_speed"
        return SlotExtractor.extract(tool = tool, action = action, utterance = utterance)
    }

    private val ADJUST_DELTA_FIXTURES = listOf(
        // Stated amount riding a unit or sitting next to the direction word.
        Pair("volume", "Bump the volume up 10 percent") to 10.0,
        Pair("volume", "Drop the volume down 7.") to -7.0,
        Pair("effects", "Speed it up 0.5x.") to 0.5,
        // Direction only: the signed default step.
        Pair("volume", "Turn it down.") to -2.0,
        Pair("volume", "Make it louder.") to 2.0,
        Pair("effects", "Make it faster.") to 0.25,
        Pair("effects", "Slow it down.") to -0.25,
        // No stated direction: slot failure, never a guessed sign.
        Pair("volume", "Change the volume.") to null,
        Pair("effects", "Change the speed.") to null,
        // An unrelated number is not an amount, and does not block the direction default.
        Pair("volume", "Turn it up while I listen to episode 5.") to 2.0,
        // No spoken direction with a stated amount is refused.
        Pair("volume", "Change the volume by five.") to null,
        Pair("effects", "Change the speed by 0.5.") to null,
    )

    @Test
    fun seekControlAttachedUnitStillParses() {
        // Word boundaries on number words must not break attached numeric units.
        val r = SlotExtractor.extract(
            tool = "playback",
            action = "seek_relative",
            utterance = "go back 10minutes",
        )
        assertEquals(-600.0, (r?.params?.get("delta_seconds") as? Number)?.toDouble()!!, 0.0)
    }

    private fun extractedDelta(params: Map<String, Any?>?): Double =
        (params?.get("delta") as? Number)?.toDouble()
            ?: error("no extracted delta in $params")

    @Test
    fun spokenAmountOverBoundIsSlotFailure() {
        // "Speed it up by 5" neither executes +5 nor falls back to +0.25.
        assertNull(SlotExtractor.extract("effects", "adjust_speed", "Speed it up by 5."))
    }

    @Test
    fun mapperBoundGuardsAreSecondSafetyNet() {
        // Direct mapper checks, bypassing extraction: volume ≤100, speed ≤4.5 inclusive, finite.
        val mapper = ToolCallMapper()
        assertNull("volume 101 must refuse", mapper.map(ToolCall("volume", "adjust_volume", mapOf("delta" to 101))))
        assertNull("speed 4.6 must refuse", mapper.map(ToolCall("effects", "adjust_speed", mapOf("delta" to 4.6))))
        // Inclusive boundaries execute.
        assertNotNull(mapper.map(ToolCall("volume", "adjust_volume", mapOf("delta" to 100))))
        val speed45 = mapper.map(ToolCall("effects", "adjust_speed", mapOf("delta" to 4.5)))
        assertEquals(4.5, ((speed45 as VoiceIntent.Effects.AdjustSpeed).delta), 0.0)
    }

    @Test
    fun defaultVocabularyMatchesExtraction() {
        // The default step shares the extraction direction vocabulary: "drop" is negative.
        val r = extractAdjust("volume", "Drop the volume.")
        assertEquals(-2.0, extractedDelta(r?.params), 0.0)
    }

    @Test
    fun sharedAdjustDeltaFixtures() {
        for ((key, expected) in ADJUST_DELTA_FIXTURES) {
            val (tool, utterance) = key
            val extracted = extractAdjust(tool, utterance)
            if (expected == null) {
                assertNull(
                    "no stated direction must be refused, never guessed: $utterance",
                    extracted?.let { ToolCallMapper().map(it) },
                )
            } else {
                assertNotNull("fixture must extract to an executable call: $utterance", extracted)
                val mapped = extracted?.let { ToolCallMapper().map(it) }
                assertNotNull("extracted call must map: $utterance", mapped)
                val delta = when (mapped) {
                    is VoiceIntent.Volume.AdjustVolume -> mapped.delta.toDouble()
                    is VoiceIntent.Effects.AdjustSpeed -> mapped.delta
                    else -> null
                }
                assertEquals("utterance '$utterance'", expected, delta!!, 0.0)
            }
        }
    }

    @Test
    fun extract_alternatives_takeTheLastStatedAmount() {
        // Shared rule (recognition-pipeline.md, "Slot extraction"): acting on the last amount
        // said is faster than a cloud round trip and easy to redo.
        for (utterance in listOf(
            "skip ten or twenty seconds",
            "skip ten seconds or twenty seconds",
        )) {
            val call = SlotExtractor.extract("playback", "seek_relative", utterance)
            assertEquals("[$utterance]", 20.0, (call!!.params["delta_seconds"] as Number).toDouble(), 0.0)
        }
    }

    @Test
    fun extract_compoundAlternatives_keepTheWinnersCompoundText() {
        // The winner keeps its whole compound amount ("one minute thirty seconds"), not
        // just its first number word — the rewrite must not turn it into "one seconds".
        // Forward and reverse: the LAST stated amount wins either way.
        for ((utterance, expected) in listOf(
            "skip two minutes or one minute thirty seconds" to 90.0,
            "skip two minutes or one minute and thirty seconds" to 90.0,
            "rewind one minute thirty seconds or two minutes" to -120.0,
        )) {
            val call = SlotExtractor.extract("playback", "seek_relative", utterance)
            assertEquals("[$utterance]", expected, (call!!.params["delta_seconds"] as Number).toDouble(), 0.0)
        }
    }

    @Test
    fun extract_bareTailCoversArticlesAndPointDecimals() {
        // The bare-tail quantity matches core's _QUANTITY: a lone "a"/"an" before the unit
        // ("skip a minute thirty" is 90), and "point" decimals count as amounts both as the
        // tail ("skip one point five minutes ten" is 100) and as a second step ("skip thirty
        // seconds then two point five" refuses).
        val sleeps = SlotExtractor.extract("sleep", "set", "set a sleep timer for an hour ten")
        assertEquals("sleep", 70.0, (sleeps!!.params["minutes"] as Number).toDouble(), 0.0)
        for ((utterance, expected) in listOf(
            "sleep in an hour and ten minutes" to 70.0,
            "sleep in half an hour" to 30.0,
        )) {
            val call = SlotExtractor.extract("sleep", "set", utterance)
            assertEquals("[$utterance]", expected, (call!!.params["minutes"] as Number).toDouble(), 0.0)
        }
        for ((utterance, expected) in listOf(
            "skip a minute thirty" to 90.0,
            "skip a minute thirty seconds" to 90.0,
            "skip a minute and thirty seconds" to 90.0,
            "rewind a minute ten" to -70.0,
            "skip one point five minutes ten" to 100.0,
        )) {
            val call = SlotExtractor.extract("playback", "seek_relative", utterance)
            assertEquals("[$utterance]", expected, (call!!.params["delta_seconds"] as Number).toDouble(), 0.0)
        }
        assertEquals(
            "a second step with a point decimal is a slot failure",
            null,
            SlotExtractor.extract("playback", "seek_relative", "skip thirty seconds then two point five"),
        )
    }

    @Test
    fun extract_compoundWinner_bareTailIsTheSmallerUnit() {
        // A multi-span compound winner keeps its bare tail as the next smaller unit (core
        // main a2d0dbfa): "skip two minutes or one minute thirty" is 90 — the winner's bare
        // "thirty" is seconds, never the abandoned "minutes". A single-span unitless winner
        // still borrows.
        for ((utterance, expected) in listOf(
            "skip two minutes or one minute thirty" to 90.0,
            "skip two minutes or one minute and thirty" to 90.0,
            "rewind one minute thirty or two minutes" to -120.0,
            "skip ten seconds or twenty" to 20.0,
            "rewind two minutes or three" to -180.0,
        )) {
            val call = SlotExtractor.extract("playback", "seek_relative", utterance)
            assertEquals("[$utterance]", expected, (call!!.params["delta_seconds"] as Number).toDouble(), 0.0)
        }
    }

    @Test
    fun extract_selfCorrection_takesTheCorrectedAmount() {
        val call = SlotExtractor.extract("playback", "seek_relative", "skip ten, no, twenty seconds")
        assertEquals(20.0, (call!!.params["delta_seconds"] as Number).toDouble(), 0.0)
    }

    @Test
    fun extract_whenToActCondition_isASlotFailure_withOrWithoutAnAmount() {
        // Executing now ignores the condition; a plausible addressed command is never
        // answered with no_match — extract fails, the caller defers to the cloud.
        assertNull(SlotExtractor.extract("playback", "seek_relative", "when this ends, rewind ten seconds"))
        assertNull(SlotExtractor.extract("playback", "seek_relative", "when this ends, rewind"))
    }

    @Test
    fun extract_hedgeKeepsTheStatedAmount_andCompoundDurations() {
        val hedged = SlotExtractor.extract("playback", "seek_relative", "skip ten or so seconds")
        assertEquals(10.0, (hedged!!.params["delta_seconds"] as Number).toDouble(), 0.0)
        val descending = SlotExtractor.extract("playback", "seek_relative", "go back one minute thirty seconds")
        assertEquals(-90.0, (descending!!.params["delta_seconds"] as Number).toDouble(), 0.0)
        val fraction = SlotExtractor.extract("playback", "seek_relative", "skip a minute and a half")
        assertEquals(90.0, (fraction!!.params["delta_seconds"] as Number).toDouble(), 0.0)
    }
}
