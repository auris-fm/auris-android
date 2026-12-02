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

    // ---- Shared adjust-delta repair fixtures (core _slot_repair.py, "Adjust delta").
    // The contract: adjust delta is signed and non-zero. Missing or zero is repaired only
    // from what the utterance states — a stated amount and direction give that signed
    // amount, a stated direction without an amount gives the signed default (±2 volume,
    // ±0.25 speed); with no stated direction it is a slot failure, never a guessed sign.

    private fun repairAdjust(tool: String, params: Map<String, Any?>, utterance: String) =
        SlotRepair.repair(
            raw = "<|tool_call_start|>[" + tool + "(action='" +
                (if (tool == "volume") "adjust_volume" else "adjust_speed") +
                (if (params.isEmpty()) "" else ", " + params.entries.joinToString(", ") { (k, v) -> "$k=$v" }) +
                "')]<|tool_call_end|>",
            utterance = utterance,
            tool = tool,
            action = if (tool == "volume") "adjust_volume" else "adjust_speed",
        )

    @Test
    fun sharedFixture_missingDelta_statedAmountAndDirection_givesSignedAmount() {
        assertEquals(
            -5,
            repairAdjust("volume", emptyMap(), "turn the volume down by five")!!.params["delta"],
        )
        assertEquals(
            0.5,
            (repairAdjust("effects", emptyMap(), "turn the speed up by half a point")!!.params["delta"] as Number).toDouble(),
            0.0,
        )
    }

    @Test
    fun sharedFixture_zeroDelta_statedAmountAndDirection_givesSignedAmount() {
        assertEquals(
            4,
            repairAdjust("volume", mapOf("delta" to 0), "turn the volume up by four")!!.params["delta"],
        )
        assertEquals(
            -0.25,
            (repairAdjust("effects", mapOf("delta" to 0.0), "turn the speed down by a quarter")?.params?.get("delta") as? Number)?.toDouble(),
        )
    }

    @Test
    fun sharedFixture_directionOnly_takesTheSignedDefault() {
        assertEquals(
            -2,
            repairAdjust("volume", emptyMap(), "turn the volume down")!!.params["delta"],
        )
        assertEquals(
            0.25,
            (repairAdjust("effects", mapOf("delta" to 0.0), "make it faster")!!.params["delta"] as Number).toDouble(),
            0.0,
        )
    }

    @Test
    fun sharedFixture_noStatedDirection_isASlotFailure_neverAGuessedSign() {
        // With no stated direction there is no sign to repair from: whatever the repair stage
        // returns, the mapper must refuse it — a zero or absent delta never becomes an intent,
        // and no sign is ever guessed.
        val mapper = ToolCallMapper()
        for (case in listOf(
            repairAdjust("volume", mapOf("delta" to 0), "set the volume somehow"),
            repairAdjust("effects", emptyMap(), "do the speed thing"),
        )) {
            assertNull(case?.let { mapper.map(it) })
        }
    }

    @Test
    fun sharedFixture_producedNonZeroSignIsAuthoritative_magnitudeCorrected() {
        // A produced negative must never flip positive; only the magnitude is corrected.
        assertEquals(
            -2,
            repairAdjust("volume", mapOf("delta" to -2), "turn the volume down by half")!!.params["delta"],
        )
    }
}
