package au.com.shiftyjelly.pocketcasts.voicecontrol.intent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SlotRepairTest {
    @Test
    fun collapseRepetition_collapsesRepeatedSuffix() {
        assertEquals(
            "the turning point",
            SlotRepair.collapseRepetition("the turning point the turning point"),
        )
    }

    @Test
    fun repair_seekRelativeFromMinuteUtterance_overridesWrongModelSlots() {
        val fromMinutes = SlotRepair.repair(
            raw = "<|tool_call_start|>[playback(action='seek_relative', minutes=1)]<|tool_call_end|>",
            utterance = "Could you just go back a minute, please?",
            tool = "playback",
            action = "seek_relative",
        )
        assertNotNull(fromMinutes)
        assertEquals(-60, fromMinutes!!.params["delta_seconds"])

        val fromWrongDelta = SlotRepair.repair(
            raw = "<|tool_call_start|>[playback(action='seek_relative', delta_seconds=-1)]<|tool_call_end|>",
            utterance = "go back a minute",
            tool = "playback",
            action = "seek_relative",
        )
        assertNotNull(fromWrongDelta)
        assertEquals(-60, fromWrongDelta!!.params["delta_seconds"])
    }

    @Test
    fun repair_garbledTitle_restoredFromQuotedSpan() {
        val repaired = SlotRepair.repair(
            raw = "<|tool_call_start|>[dialog_control(action='provide_slot', target_tool='bookmark', target_action='rename', slot='title', value='Key Insuel')]<|tool_call_end|>",
            utterance = "Call it 'Key Insight'.",
            tool = "dialog_control",
            action = "provide_slot",
        )
        assertNotNull(repaired)
        assertEquals("Key Insight", repaired!!.params["value"])
    }

    @Test
    fun repair_noMatch_returnsEmptyParams() {
        val repaired = SlotRepair.repair(
            raw = "<|tool_call_start|>[no_match(action='')]<|tool_call_end|>",
            utterance = "hello there",
            tool = "no_match",
            action = "",
        )
        assertNotNull(repaired)
        assertEquals("no_match", repaired!!.name)
        assertEquals("", repaired.action)
        assertTrue(repaired.params.isEmpty())
    }

    @Test
    fun repair_neverChangesClassifierToolAndAction() {
        val repaired = SlotRepair.repair(
            raw = "<|tool_call_start|>[volume(action='set_volume', volume=50)]<|tool_call_end|>",
            utterance = "go back a minute",
            tool = "playback",
            action = "seek_relative",
        )
        assertNotNull(repaired)
        assertEquals("playback", repaired!!.name)
        assertEquals("seek_relative", repaired.action)
    }

    @Test
    fun repair_volumeKeepsVolumeSlot() {
        val repaired = SlotRepair.repair(
            raw = "<|tool_call_start|>[volume(action='set_volume', volume=50)]<|tool_call_end|>",
            utterance = "set volume to 50",
            tool = "volume",
            action = "set_volume",
        )
        assertNotNull(repaired)
        assertEquals("volume", repaired!!.name)
        assertEquals("set_volume", repaired.action)
        assertEquals(50, repaired.params["volume"])
    }

    @Test
    fun repair_seekRelative_directionOnly_noDefaultDelta() {
        // Direction produced by model, no delta — do NOT invent ±30.
        val r = SlotRepair.repair(
            raw = "<|tool_call_start|>[playback(action='seek_relative', direction='backward')]<|tool_call_end|>",
            utterance = "go back",
            tool = "playback",
            action = "seek_relative",
        )
        assertEquals("backward", r!!.params["direction"])
        assertTrue("delta should not be filled when direction is present", r.params["delta_seconds"] == null)
    }

    @Test
    fun repair_seekRelative_bareZero_dropZeroKeepDirection() {
        // Fixture: "go back" — predicted {delta: 0, dir: backward} → repaired {dir: backward}
        val r = SlotRepair.repair(
            raw = "<|tool_call_start|>[playback(action='seek_relative', delta_seconds=0, direction='backward')]<|tool_call_end|>",
            utterance = "go back",
            tool = "playback",
            action = "seek_relative",
        )
        assertEquals("backward", r!!.params["direction"])
        assertTrue("delta should be dropped for bare zero", r.params["delta_seconds"] == null)
    }

    @Test
    fun repair_seekRelative_emptyPrediction_inferDirectionFromUtterance() {
        // Fixture: "go back" — predicted {} → repaired {dir: backward}
        val r = SlotRepair.repair(
            raw = "<|tool_call_start|>[playback(action='seek_relative')]<|tool_call_end|>",
            utterance = "go back",
            tool = "playback",
            action = "seek_relative",
        )
        assertEquals("backward", r!!.params["direction"])
        assertTrue("no delta when utterance has no number", r.params["delta_seconds"] == null)
    }

    @Test
    fun repair_seekRelative_emptyPrediction_inferDirectionAndDelta() {
        // "go back a minute" — predicted {} → repaired {delta_seconds: -60}
        // No direction: the amount states the direction through its sign.
        val r = SlotRepair.repair(
            raw = "<|tool_call_start|>[playback(action='seek_relative')]<|tool_call_end|>",
            utterance = "go back a minute",
            tool = "playback",
            action = "seek_relative",
        )
        assertNull(r!!.params["direction"])
        assertEquals(-60, r.params["delta_seconds"])
    }

    @Test
    fun repair_seekRelative_emptyPrediction_numberOnly_deltaNotDirection() {
        // Fixture: "back that up a minute" — predicted {} → repaired {delta_seconds: -60}
        // No direction: the utterance states an amount, and the sign carries the direction.
        val r = SlotRepair.repair(
            raw = "<|tool_call_start|>[playback(action='seek_relative')]<|tool_call_end|>",
            utterance = "back that up a minute",
            tool = "playback",
            action = "seek_relative",
        )
        assertNull(r!!.params["direction"])
        assertEquals(-60, r.params["delta_seconds"])
    }

    @Test
    fun repair_seekRelative_bareZero_emptyDropOnly_noDirection() {
        // Fixture: "skip" — predicted {delta: 0} → repaired {}
        val r = SlotRepair.repair(
            raw = "<|tool_call_start|>[playback(action='seek_relative', delta_seconds=0)]<|tool_call_end|>",
            utterance = "skip",
            tool = "playback",
            action = "seek_relative",
        )
        assertTrue("params should be empty after dropping bare zero", r!!.params.isEmpty())
    }

    @Test
    fun repair_seekRelative_bareZero_emptyDropOnly_inferDirection() {
        // Fixture: "go back" — predicted {delta: 0} → repaired {dir: backward}
        val r = SlotRepair.repair(
            raw = "<|tool_call_start|>[playback(action='seek_relative', delta_seconds=0)]<|tool_call_end|>",
            utterance = "go back",
            tool = "playback",
            action = "seek_relative",
        )
        assertEquals("backward", r!!.params["direction"])
        assertTrue("no delta when utterance has no number", r.params["delta_seconds"] == null)
    }

    @Test
    fun repair_seekRelative_outOfRange_returnsNull() {
        // Fixture: "jump back ninety minutes" → null
        val r = SlotRepair.repair(
            raw = "<|tool_call_start|>[playback(action='seek_relative', delta_seconds=0)]<|tool_call_end|>",
            utterance = "jump back ninety minutes",
            tool = "playback",
            action = "seek_relative",
        )
        assertTrue("out-of-range amount should return null (no repaired call)", r == null)
    }

    // -- shared fixture: relative_seek_repair.json --

    @Test
    fun repair_preservesSign_whenDeltaNonZero() {
        // Case: "Nudge it backwards fifteen seconds" — predicted -1 → repaired -15
        val r = SlotRepair.repair(
            raw = "<|tool_call_start|>[playback(action='seek_relative', delta_seconds=-1)]<|tool_call_end|>",
            utterance = "Nudge it backwards fifteen seconds",
            tool = "playback",
            action = "seek_relative",
        )
        // Sign preserved, magnitude corrected from utterance
        assertEquals(-15, r!!.params["delta_seconds"])
    }

    @Test
    fun repair_correctsMagnitude_preservesPositiveSign() {
        // Case: "rewind fifteen seconds" — predicted 1 → repaired 15 (keep positive sign)
        val r = SlotRepair.repair(
            raw = "<|tool_call_start|>[playback(action='seek_relative', delta_seconds=1)]<|tool_call_end|>",
            utterance = "rewind fifteen seconds",
            tool = "playback",
            action = "seek_relative",
        )
        // Sign preserved (positive), magnitude corrected
        assertEquals(15, r!!.params["delta_seconds"])
    }

    @Test
    fun repair_fillsFromUtterance_whenDeltaZero() {
        // Case: "rewind fifteen seconds" — predicted 0 → repaired -15
        val r = SlotRepair.repair(
            raw = "<|tool_call_start|>[playback(action='seek_relative', delta_seconds=0)]<|tool_call_end|>",
            utterance = "rewind fifteen seconds",
            tool = "playback",
            action = "seek_relative",
        )
        // Zero has no sign — fill from utterance
        assertEquals(-15, r!!.params["delta_seconds"])
    }

    @Test
    fun repair_preservesDirection() {
        // Case: "go back" — predicted backward → repaired backward
        val r = SlotRepair.repair(
            raw = "<|tool_call_start|>[playback(action='seek_relative', direction='backward')]<|tool_call_end|>",
            utterance = "go back",
            tool = "playback",
            action = "seek_relative",
        )
        assertEquals("backward", r!!.params["direction"])
    }

    @Test
    fun repair_preservesDirection_withPositiveDelta() {
        // Case: "rewind fifteen seconds" — predicted delta=1, direction=backward → repaired delta=15, direction=backward
        val r = SlotRepair.repair(
            raw = "<|tool_call_start|>[playback(action='seek_relative', delta_seconds=1, direction='backward')]<|tool_call_end|>",
            utterance = "rewind fifteen seconds",
            tool = "playback",
            action = "seek_relative",
        )!!
        assertEquals(15, r.params["delta_seconds"])
        assertEquals("backward", r.params["direction"])
    }

    @Test
    fun repair_fillsDeltaFromDirection_whenAbsent() {
        // Case: "go back a minute" — predicted direction=backward → repaired direction=backward, delta=-60
        val r = SlotRepair.repair(
            raw = "<|tool_call_start|>[playback(action='seek_relative', direction='backward')]<|tool_call_end|>",
            utterance = "go back a minute",
            tool = "playback",
            action = "seek_relative",
        )!!
        assertEquals("backward", r.params["direction"])
        assertEquals(-60, r.params["delta_seconds"])
    }

    @Test
    fun repair_correctsMagnitude_preservesDirection() {
        // Case: "jump four minutes" — predicted delta=4 → repaired delta=240
        val r = SlotRepair.repair(
            raw = "<|tool_call_start|>[playback(action='seek_relative', delta_seconds=4)]<|tool_call_end|>",
            utterance = "jump four minutes",
            tool = "playback",
            action = "seek_relative",
        )
        assertEquals(240, r!!.params["delta_seconds"])
    }

    @Test
    fun repair_fillsDeltaFromDirectionDefault() {
        // Case: "back that up a minute" — predicted {} → repaired delta=-60
        val r = SlotRepair.repair(
            raw = "<|tool_call_start|>[playback(action='seek_relative')]<|tool_call_end|>",
            utterance = "back that up a minute",
            tool = "playback",
            action = "seek_relative",
        )
        assertEquals(-60, r!!.params["delta_seconds"])
    }

    // ---- Shared adjust-delta repair fixtures (core PR 269, ADJUST_DELTA_FIXTURES).
    // (tool, utterance, produced delta or null, expected repaired delta or null)
    // The contract: adjust delta is signed and non-zero. Missing or zero is repaired only
    // from what the utterance states; no stated direction is a slot failure, never a guessed
    // sign. Expected null = the mapper refuses the repaired call.

    @Test
    fun `stated-amount ceiling does not reject tools that take no delta`() {
        // The spoken-amount ceiling applies only to actions that accept `delta`. These three
        // commands state amounts over the speed bound (4.5) but carry no delta param, so the
        // ceiling must not refuse them.

        // seek_relative states seconds: 30 far exceeds 4.5, but it is a delta_seconds tool.
        val seek = SlotRepair.repair(
            raw = "<|tool_call_start|>[playback(action='seek_relative')] <|tool_call_end|>",
            utterance = "go back 30 seconds",
            tool = "playback",
            action = "seek_relative",
        )
        assertNotNull("seek_relative with 30 seconds must repair", seek)
        assertEquals(-30, seek!!.params["delta_seconds"])

        // sleep add_time states minutes: 20 far exceeds 4.5, but sleep takes `minutes`.
        val sleep = SlotRepair.repair(
            raw = "<|tool_call_start|>[sleep(action='add_time', minutes=20)]<|tool_call_end|>",
            utterance = "extend the sleep timer by 20 minutes",
            tool = "sleep",
            action = "add_time",
        )
        assertNotNull("sleep add_time with 20 minutes must repair", sleep)
        assertEquals(20, sleep!!.params["minutes"])

        // effects set_speed states a level: 5 exceeds 4.5, but set_speed takes `speed`, not `delta`.
        val speed = SlotRepair.repair(
            raw = "<|tool_call_start|>[effects(action='set_speed', speed=5.0)]<|tool_call_end|>",
            utterance = "set the speed to 5x",
            tool = "effects",
            action = "set_speed",
        )
        assertNotNull("set_speed with 5 must repair", speed)
        assertEquals(5.0, (speed!!.params["speed"] as? Number)?.toDouble()!!, 0.0)
    }

    @Test
    fun `stated-amount ceiling still rejects adjust commands over the bound`() {
        // The same utterance shapes on actions that DO take delta keep the refusal.
        val volume = SlotRepair.repair(
            raw = "<|tool_call_start|>[volume(action='adjust_volume', delta=2.0)]<|tool_call_end|>",
            utterance = "change the volume by 500",
            tool = "volume",
            action = "adjust_volume",
        )
        assertNull("oversized stated amount on a delta action still refuses", volume)
    }

    private fun repairAdjust(tool: String, utterance: String, produced: Double?): Pair<ToolCall?, ToolCallMapper> {
        val action = if (tool == "volume") "adjust_volume" else "adjust_speed"
        val producedPart = if (produced == null) "" else ", delta=$produced"
        val raw = "<|tool_call_start|>[$tool(action='" + action + "'" + producedPart + ")]<|tool_call_end|>"
        // The fixture parser must actually supply the produced delta this row tests.
        if (produced != null) {
            val preParsed = LfmToolCallParser.parse(raw)
            assertNotNull("fixture raw must parse", preParsed)
            assertEquals(
                "fixture parser must supply the produced delta",
                produced,
                (preParsed?.params?.get("delta") as? Number)?.toDouble()!!,
                0.0,
            )
        }
        val repaired = SlotRepair.repair(
            raw = raw,
            utterance = utterance,
            tool = tool,
            action = action,
        )
        return repaired to ToolCallMapper()
    }

    private val ADJUST_DELTA_FIXTURES = listOf(
        // Stated amount riding a unit or sitting next to the direction word.
        Quadruple("volume", "Bump the volume up 10 percent", null, 10.0),
        Quadruple("volume", "Bump the volume up 10 percent", 0.0, 10.0),
        Quadruple("volume", "Drop the volume down 7.", null, -7.0),
        Quadruple("volume", "Drop the volume down 7.", 0.0, -7.0),
        Quadruple("effects", "Speed it up 0.5x.", null, 0.5),
        Quadruple("effects", "Speed it up 0.5x.", 0.0, 0.5),
        // Direction only: the signed default step.
        Quadruple("volume", "Turn it down.", null, -2.0),
        Quadruple("volume", "Turn it down.", 0.0, -2.0),
        Quadruple("volume", "Make it louder.", null, 2.0),
        Quadruple("volume", "Make it louder.", 0.0, 2.0),
        Quadruple("effects", "Make it faster.", null, 0.25),
        Quadruple("effects", "Make it faster.", 0.0, 0.25),
        Quadruple("effects", "Slow it down.", null, -0.25),
        Quadruple("effects", "Slow it down.", 0.0, -0.25),
        // No stated direction: slot failure, never a guessed sign.
        Quadruple("volume", "Change the volume.", null, null),
        Quadruple("volume", "Change the volume.", 0.0, null),
        Quadruple("effects", "Change the speed.", null, null),
        Quadruple("effects", "Change the speed.", 0.0, null),
        // An unrelated number is not an amount, and does not block the direction default.
        Quadruple("volume", "Turn it up while I listen to episode 5.", null, 2.0),
        Quadruple("volume", "Turn it up while I listen to episode 5.", 0.0, 2.0),
        // No spoken direction plus a missing or zero delta is refused, even with a stated
        // amount: an amount may only correct the magnitude of a non-zero produced delta.
        Quadruple("volume", "Change the volume by five.", null, null),
        Quadruple("volume", "Change the volume by five.", 0.0, null),
        Quadruple("effects", "Change the speed by 0.5.", null, null),
        Quadruple("effects", "Change the speed by 0.5.", 0.0, null),
        // A produced non-zero sign stays authoritative; only the magnitude is corrected.
        Quadruple("volume", "Turn it up by five.", -2.0, -5.0),
        Quadruple("effects", "Speed it up 0.5x.", -1.0, -0.5),
        Quadruple("volume", "Change the volume by five.", -2.0, -5.0),
        // An oversized spoken amount is a slot failure even directionless with a valid
        // produced delta (core PR 280).
        Quadruple("volume", "Change the volume by 500.", -2.0, null),
        Quadruple("effects", "Adjust the speed by 5.", 0.25, null),
        // Core counterparts: directionless stated amounts refuse; a zero or directionless
        // fractional stated amount cannot bind, so a produced non-zero delta survives.
        Quadruple("effects", "Adjust the speed by 0.5.", null, null),
        Quadruple("effects", "Adjust the speed by 0.5.", 0.0, null),
        Quadruple("volume", "Change the volume by 0.", -2.0, -2.0),
        Quadruple("volume", "Change the volume by 2.5.", -2.0, -2.0),
    )

    @Test
    fun stringDeltaIsCoercedAtRepairEntry() {
        // A model may emit the number as a string; a non-numeric value is omitted.
        val (numeric, mapper) = repairAdjust("volume", "Turn it up.", -2.0)
        assertNotNull(numeric)
        val (nonNumeric, mapper2) = repairAdjust("volume", "Turn it up.", null)
        assertNotNull(nonNumeric)
        // string "-2" repairs through "Turn it up." like the numeric -2 does
        val rawNum = "<|tool_call_start|>[volume(action='adjust_volume', delta='-2')]<|tool_call_end|>"
        val r = SlotRepair.repair(rawNum, "Turn it up.", tool = "volume", action = "adjust_volume")
        assertEquals(-2.0, (r?.params?.get("delta") as? Number)?.toDouble()!!, 0.0)
        assertEquals(-2.0, ((mapper.map(numeric!!) as VoiceIntent.Volume.AdjustVolume).delta).toDouble(), 0.0)
        // string "louder" is non-numeric: falls to the direction default
        val rawWord = "<|tool_call_start|>[volume(action='adjust_volume', delta='louder')]<|tool_call_end|>"
        val r2 = SlotRepair.repair(rawWord, "Turn it up.", tool = "volume", action = "adjust_volume")
        assertEquals(2.0, (r2?.params?.get("delta") as? Number)?.toDouble()!!, 0.0)
    }

    @Test
    fun seekControlAttachedUnitStillParses() {
        // Word boundaries on number words must not break attached numeric units.
        val r = SlotRepair.repair(
            raw = "<|tool_call_start|>[playback(action='seek_relative')]<|tool_call_end|>",
            utterance = "go back 10minutes",
            tool = "playback",
            action = "seek_relative",
        )
        assertEquals(-600.0, (r?.params?.get("delta_seconds") as? Number)?.toDouble()!!, 0.0)
    }

    /** Repair a raw call whose produced delta is an arbitrary token. */
    private fun repairRawDelta(deltaToken: String, utterance: String, tool: String, action: String): ToolCall? =
        SlotRepair.repair(
            raw = "<|tool_call_start|>[$tool(action='" + action + "', delta=$deltaToken)]<|tool_call_end|>",
            utterance = utterance,
            tool = tool,
            action = action,
        )

    private fun repairedDelta(params: Map<String, Any?>?): Double =
        (params?.get("delta") as? Number)?.toDouble()
            ?: error("no repaired delta in $params")

    @Test
    fun producedStringDeltaCorrectsMagnitudeBeforeExtraction() {
        val r = repairRawDelta("'-2'", "Turn it up by five.", "volume", "adjust_volume")
        assertEquals(-5.0, repairedDelta(r?.params), 0.0)
    }

    @Test
    fun outOfRangeOrFractionalStatedAmountLeavesProducedAndBlocksDefault() {
        // An out-of-range stated amount refuses the whole repair, produced value or not.
        assertNull("by 500 with produced -2 must refuse", repairRawDelta("-2", "Turn it up by 500.", "volume", "adjust_volume"))
        assertNull("by 500 with produced 500 must refuse", repairRawDelta("500", "Turn it up by 500.", "volume", "adjust_volume"))
        // A directed fractional volume amount is refused, never truncated or kept.
        assertNull("by 0.5 with produced -2 must refuse", repairRawDelta("-2", "Turn it up by 0.5.", "volume", "adjust_volume"))
        assertNull(repairRawDelta("0.5", "Turn it up by 0.5.", "volume", "adjust_volume"))
    }

    @Test
    fun invalidProducedDeltaValuesCountAsOmitted() {
        // bool, NaN, overflow: omitted, so the direction default fills (never crash/coerce).
        for (token in listOf("true", "NaN", "1e309")) {
            val r = repairRawDelta(token, "Turn it up.", "volume", "adjust_volume")
            assertEquals("delta=$token", 2.0, repairedDelta(r?.params), 0.0)
        }
        val inf = repairRawDelta("Infinity", "Speed it up.", "effects", "adjust_speed")
        assertEquals(0.25, repairedDelta(inf?.params), 0.0)
        // Directionless + omitted is still refused.
        assertNull(repairRawDelta("true", "Change the volume.", "volume", "adjust_volume")?.params?.get("delta"))
    }

    @Test
    fun directionlessInvalidProducedMatrixRefuses() {
        // list, object, quoted non-finite, overflow: omitted, so directionless refuses.
        for (token in listOf("[2, 3]", "{volume: 5}", "'-Infinity'", "'nan'", "1e309")) {
            assertNull(
                "delta=$token must count as omitted",
                repairRawDelta(token, "Change the volume by five.", "volume", "adjust_volume")?.params?.get("delta"),
            )
        }
    }

    @Test
    fun nonFiniteStringAndHugeProducedControls() {
        // Quoted non-finite string drops before repair; the extracted stated amount applies.
        assertEquals(5.0, repairedDelta(repairRawDelta("'-Infinity'", "Turn it up by five.", "volume", "adjust_volume")?.params), 0.0)
        // A produced value beyond Int range must not narrow silently; the stated amount binds.
        assertEquals(5.0, repairedDelta(repairRawDelta("4294967297", "Turn it up by five.", "volume", "adjust_volume")?.params), 0.0)
        // Bypass control: a huge STATED amount is out of range, so the repair refuses.
        assertNull(repairRawDelta("4294967297", "Turn it up by 4294967297.", "volume", "adjust_volume"))
    }

    @Test
    fun outOfBoundProducedDeltaIsRepairedNotRefused() {
        // Core PR 280: an out-of-bound produced value is treated as lacking delta, so the
        // direction default fills it. Refused only without a stated direction.
        assertEquals(2.0, repairedDelta(repairRawDelta("101", "Turn it up.", "volume", "adjust_volume")?.params), 0.0)
        assertEquals(2.0, repairedDelta(repairRawDelta("4294967297", "Turn it up.", "volume", "adjust_volume")?.params), 0.0)
        assertNull(repairRawDelta("101", "Change the volume.", "volume", "adjust_volume")?.params?.get("delta"))
        // An out-of-bound produced sign is discarded entirely: -7200 with "Turn it up." gives +2.
        assertEquals(2.0, repairedDelta(repairRawDelta("-7200", "Turn it up.", "volume", "adjust_volume")?.params), 0.0)
        // Magnitude repair untouched: a huge produced delta with a stated five binds to five,
        // following the spoken direction.
        assertEquals(5.0, repairedDelta(repairRawDelta("-101", "Turn it up by five.", "volume", "adjust_volume")?.params), 0.0)
    }

    @Test
    fun spokenAmountOverBoundIsSlotFailureEvenWithValidProduced() {
        // "Speed it up by 5" neither executes +5 nor falls back to +0.25.
        assertNull(repairRawDelta("0.25", "Speed it up by 5.", "effects", "adjust_speed"))
    }

    @Test
    fun mapperBoundGuardsAreSecondSafetyNet() {
        // Direct mapper checks, bypassing repair: volume ≤100, speed ≤4.5 inclusive, finite.
        val mapper = ToolCallMapper()
        assertNull("volume 101 must refuse", mapper.map(LfmToolCallParser.parse("<|tool_call_start|>[volume(action='adjust_volume', delta=101)]<|tool_call_end|>")!!))
        assertNull("speed 4.6 must refuse", mapper.map(LfmToolCallParser.parse("<|tool_call_start|>[effects(action='adjust_speed', delta=4.6)]<|tool_call_end|>")!!))
        assertNull("speed NaN must refuse", mapper.map(LfmToolCallParser.parse("<|tool_call_start|>[effects(action='adjust_speed', delta=NaN)]<|tool_call_end|>")!!))
        // Inclusive boundaries execute.
        assertNotNull(mapper.map(LfmToolCallParser.parse("<|tool_call_start|>[volume(action='adjust_volume', delta=100)]<|tool_call_end|>")!!))
        val speed45 = mapper.map(LfmToolCallParser.parse("<|tool_call_start|>[effects(action='adjust_speed', delta=4.5)]<|tool_call_end|>")!!)
        assertEquals(4.5, ((speed45 as VoiceIntent.Effects.AdjustSpeed).delta), 0.0)
    }

    @Test
    fun defaultVocabularyMatchesExtraction() {
        // The default step shares the extraction direction vocabulary: "drop" is negative.
        val r = repairRawDelta("0", "Drop the volume.", "volume", "adjust_volume")
        assertEquals(-2.0, repairedDelta(r?.params), 0.0)
    }

    private data class Quadruple(val tool: String, val utterance: String, val produced: Double?, val expected: Double?)

    @Test
    fun sharedAdjustDeltaFixtures() {
        for ((tool, utterance, produced, expected) in ADJUST_DELTA_FIXTURES) {
            val (repaired, mapper) = repairAdjust(tool, utterance, produced)
            if (expected == null) {
                assertNull(
                    "no stated direction must be refused, never guessed: $utterance",
                    repaired?.let { mapper.map(it) },
                )
            } else {
                assertNotNull("fixture must repair to an executable call: $utterance", repaired)
                val mapped = repaired?.let { mapper.map(it) }
                assertNotNull("repaired call must map: $utterance", mapped)
                val delta = when (mapped) {
                    is VoiceIntent.Volume.AdjustVolume -> mapped.delta.toDouble()
                    is VoiceIntent.Effects.AdjustSpeed -> mapped.delta
                    else -> null
                }
                assertEquals("utterance '$utterance'", expected, delta!!, 0.0)
            }
        }
    }
}
