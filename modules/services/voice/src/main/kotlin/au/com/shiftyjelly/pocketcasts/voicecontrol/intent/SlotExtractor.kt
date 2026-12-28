package au.com.shiftyjelly.pocketcasts.voicecontrol.intent

object SlotExtractor {
    /**
     * THE extract-from-transcript entry point (recognition-pipeline.md, "Slot extraction"):
     * from the classified `(tool, action)` and the user transcript alone, return the call the
     * phones execute — or null when extraction fails. Every value comes from what the utterance
     * states or from a documented default; nothing is read from a model-produced tool call,
     * because on-device generation was removed (the decode produced padding on every request,
     * and every executed slot already came from this deterministic step). Null is a slot
     * FAILURE: the caller defers to the cloud, it is never `no_match` and never a guessed
     * local execution. Matches training `extract_call` (the shared fixture pins
     * the parity).
     */
    fun extract(
        tool: String,
        action: String,
        utterance: String,
    ): ToolCall? {
        if (tool.isEmpty() || tool == "no_match") return null
        // Core main a2d0dbfa: a second step after a stated duration is a slot FAILURE — the
        // contract has no summing rule, and acting on the first amount alone is not what was
        // said ("skip thirty seconds then two minutes"). Checked on the raw transcript,
        // before the correction and alternatives rules collapse it.
        if (readsDurations(tool, action) && statesASecondStep(utterance, tool, action)) return null
        // Shared slot-extraction rules (recognition-pipeline.md, "Slot extraction"): a stated amount or
        // direction that extraction cannot read is a slot FAILURE, never a direction-only
        // seek or a default step; alternatives and self-corrections take the LAST stated
        // amount (acting on the last amount said is faster than a cloud round trip and easy
        // to redo); a command with a condition on WHEN to act is a slot failure, with or
        // without an amount, because executing now ignores the condition; a hedge on a
        // single amount is that amount.
        val resolved = applyAmountRules(utterance)
        if (isCondition(utterance, tool, action)) return null
        // A fractional chapter index ("open chapter 3.5") names no chapter: slot failure even
        // when the model produced an empty call.
        if ("index" in allowedParams(tool, action)) {
            for (chapter in CHAPTER_WORD_REGEX.findAll(utterance)) {
                val rest = utterance.substring(chapter.range.last + 1)
                val frac = Regex("""^\s*(\d+\.\d+)""").find(rest)?.groupValues?.get(1)?.toDoubleOrNull()
                if (frac != null && frac != frac.toInt().toDouble()) return null
            }
        }
        val hedged = HEDGE_REGEX.replace(resolved, " ")
        // Core parity (extract_call): spoken quantities must pass their slot constraints at
        // the boundary — a fractional minute or an out-of-bound value is a slot FAILURE,
        // never a silently narrowed or dropped amount.
        val spokenSlots = extractNumericSlots(tool, action, hedged)
        if (!numericSlotsSupported(tool, spokenSlots)) return null
        // Empty start: with generation gone there are no produced values — the spoken slots
        // enter only through the constrained repair loop (core repair_predicted_call(predicted={}))
        // passes the extraction as its `extracted` argument, not as the params seed).
        val call = repairParams(mutableMapOf(), hedged, tool, action) ?: return null
        // A call still missing a required slot is a slot failure (the caller defers), never
        // an execution and never a default the user did not state.
        if (!hasRequiredParams(tool, action, call.params)) return null
        return call
    }

    private fun repairParams(
        params: Map<String, Any?>,
        utterance: String,
        tool: String,
        action: String,
    ): ToolCall? {
        var current: Map<String, Any?> = params
        current = sanitizeParams(tool, action, current).toMutableMap()
        current = dropNoneLike(current).toMutableMap()
        val numericallyRepaired = repairNumericParams(tool, action, current, utterance) ?: return null
        current = numericallyRepaired.toMutableMap()
        current = repairStringParams(tool, action, current, utterance).toMutableMap()
        if (tool == "cloud_route" && action == "route") {
            // The routed request is the transcript: a missing or garbled request slot is
            // repaired from what the user actually said, never left model-authored.
            val request = current["request"] as? String
            if (request == null || looksGarbled(request)) current = current + ("request" to utterance)
        }
        current = sanitizeParams(tool, action, current).toMutableMap()
        current = dropNoneLike(current).toMutableMap()
        // Drop stated-zero delta: zero is not a real amount, so keep direction but drop the zero.
        current = dropStatedZero(tool, action, current).toMutableMap()
        current = fillSeekRelativeDefault(tool, action, current, utterance).toMutableMap()

        // An unsupported spoken amount must not clamp or default — no repaired call at all.
        if (tool == "playback" && action == "seek_relative") {
            val delta = current["delta_seconds"] as? Number
            if (delta != null) {
                val absDelta = kotlin.math.abs(delta.toDouble())
                if (absDelta > MAX_REPAIR_SECONDS) return null
            }
        }

        return ToolCall(tool, action, current)
    }

    /** Maximum repaired relative delta (1 hour). Larger amounts return null (no repaired call). */
    private const val MAX_REPAIR_SECONDS = 3600

    internal fun collapseRepetition(text: String): String {
        if (text.isEmpty()) return text
        var previous: String? = null
        var out = text
        while (previous != out) {
            previous = out
            out = WORD_REPEAT_REGEX.replace(out, "$1")
            out = THREE_WORD_REPEAT_REGEX.replace(out, "$1")
            out = TWO_WORD_REPEAT_REGEX.replace(out, "$1")
        }
        return out.replace(Regex("\\s+"), " ").trim(' ', ',')
    }

    private val WORD_REPEAT_REGEX = Regex("""\b(\w+)(?:[\s,]+\1){2,}\b""", RegexOption.IGNORE_CASE)
    private val THREE_WORD_REPEAT_REGEX =
        Regex("""\b(\w+\s+\w+\s+\w+)(?:[\s,]+\1)+\b""", RegexOption.IGNORE_CASE)
    private val TWO_WORD_REPEAT_REGEX =
        Regex("""\b(\w+\s+\w+)(?:[\s,]+\1)+\b""", RegexOption.IGNORE_CASE)

    private val STRING_KEYS = setOf(
        "episode",
        "podcast",
        "title",
        "ref",
        "query",
        "request",
        "value",
        "timeframe",
        "sort_order",
        "mode",
        "slot",
        "target_tool",
        "target_action",
        "period",
    )

    // Must cover every (tool, action) ToolCallMapper / ToolSchema can dispatch so
    // sanitizeParams does not strip legitimate generated slots.
    internal val ACTION_PARAMS: Map<Pair<String, String>, Set<String>> = mapOf(
        "playback" to "pause" to emptySet(),
        "playback" to "resume" to emptySet(),
        "playback" to "seek_relative" to setOf("delta_seconds", "direction"),
        "playback" to "seek_to" to setOf("position_seconds"),
        "playback" to "next_episode" to emptySet(),
        "effects" to "set_speed" to setOf("speed"),
        "effects" to "adjust_speed" to setOf("delta"),
        "effects" to "set_trim_mode" to setOf("mode"),
        "effects" to "set_volume_boost" to setOf("enabled"),
        "effects" to "query" to emptySet(),
        // Kept beside its canonical spelling so the two tables agree: params are sanitised by
        // (tool, action) BEFORE the mapper sees the call, so an alias the mapper accepts but this
        // table does not know would silently lose its slots. This action takes none today, which is
        // why nothing broke -- the entry is here so the next alias cannot inherit that trap.
        "effects" to "query_effects" to emptySet(),
        "volume" to "set_volume" to setOf("volume"),
        "volume" to "adjust_volume" to setOf("delta"),
        "volume" to "query" to emptySet(),
        "sleep" to "set" to setOf("minutes"),
        "sleep" to "end_of_episode" to emptySet(),
        "sleep" to "end_of_chapter" to emptySet(),
        "sleep" to "add_time" to setOf("minutes"),
        "sleep" to "cancel" to emptySet(),
        "sleep" to "query" to emptySet(),
        "chapter" to "next" to emptySet(),
        "chapter" to "previous" to emptySet(),
        "chapter" to "by_index" to setOf("index"),
        "chapter" to "by_title" to setOf("query"),
        "chapter" to "open_link" to setOf("index", "query"),
        "chapter" to "query_list" to emptySet(),
        "chapter" to "query_current" to emptySet(),
        "chapter" to "query_count" to emptySet(),
        "chapter" to "query_next" to emptySet(),
        "bookmark" to "add" to setOf("title"),
        "bookmark" to "rename" to setOf("ref", "title"),
        "bookmark" to "play" to setOf("ref"),
        "bookmark" to "delete" to setOf("ref"),
        "bookmark" to "delete_all" to emptySet(),
        "bookmark" to "query_list" to emptySet(),
        "bookmark" to "query_count" to emptySet(),
        "bookmark" to "query_nearby" to emptySet(),
        "queue" to "add_top" to setOf("episode"),
        "queue" to "add_bottom" to setOf("episode"),
        "queue" to "remove" to setOf("episode"),
        "queue" to "move_to_top" to setOf("episode"),
        "queue" to "move_to_bottom" to setOf("episode"),
        "queue" to "clear" to emptySet(),
        "queue" to "remove_by_podcast" to setOf("podcast"),
        "queue" to "sort" to setOf("sort_order"),
        "queue" to "query_contents" to emptySet(),
        "queue" to "query_next" to emptySet(),
        "queue" to "query_length" to emptySet(),
        "queue" to "query_is_queued" to setOf("episode"),
        "playback_query" to "whats_playing" to emptySet(),
        "playback_query" to "position" to emptySet(),
        "playback_query" to "time_remaining" to emptySet(),
        "playback_query" to "current_podcast" to emptySet(),
        "playback_query" to "episode_duration" to emptySet(),
        "playback_query" to "publish_date" to emptySet(),
        "playback_query" to "episode_description" to emptySet(),
        "playback_query" to "download_status" to emptySet(),
        "playback_query" to "episode_title" to emptySet(),
        "stats_query" to "listening_time" to setOf("period"),
        "stats_query" to "top_podcasts" to setOf("period"),
        "stats_query" to "episodes_finished" to setOf("period"),
        "stats_query" to "listening_streak" to emptySet(),
        "stats_query" to "subscription_count" to emptySet(),
        "stats_query" to "unplayed_total" to emptySet(),
        "stats_query" to "download_stats" to emptySet(),
        "stats_query" to "new_episodes" to setOf("timeframe"),
        "stats_query" to "time_since_last_listen" to emptySet(),
        "cloud_route" to "route" to setOf("request"),
        "dialog_control" to "begin" to setOf("target_tool", "target_action"),
        "dialog_control" to "provide_slot" to setOf("target_tool", "target_action", "slot", "value"),
        "dialog_control" to "confirm" to emptySet(),
        "dialog_control" to "deny" to emptySet(),
        "dialog_control" to "cancel" to emptySet(),
        "dialog_control" to "new_command" to setOf("value"),
        "no_match" to "" to emptySet(),
    )

    private fun allowedParams(tool: String, action: String): Set<String> = ACTION_PARAMS[tool to action] ?: emptySet()

    private fun sanitizeParams(tool: String, action: String, params: Map<String, Any?>): Map<String, Any?> {
        val allowed = allowedParams(tool, action)
        return params.filterKeys { it in allowed }
    }

    private fun dropNoneLike(params: Map<String, Any?>): Map<String, Any?> = params.filterValues { value ->
        when (value) {
            null -> false
            is String -> value.isNotBlank() && !value.equals("none", ignoreCase = true)
            else -> true
        }
    }

    /**
     * For seek_relative, drop a stated-zero delta: zero is not a real amount,
     * so keep direction but drop the zero so the utterance can supply the real magnitude.
     */
    private fun dropStatedZero(tool: String, action: String, params: Map<String, Any?>): Map<String, Any?> {
        if (tool != "playback" || action != "seek_relative") return params
        val delta = params["delta_seconds"]
        return if (delta is Number && delta.toDouble() == 0.0) {
            params - "delta_seconds"
        } else {
            params
        }
    }

    private fun repairNumericParams(
        tool: String,
        action: String,
        params: Map<String, Any?>,
        utterance: String,
    ): Map<String, Any?>? {
        val allowed = allowedParams(tool, action)
        // "open chapter 3.5" names no chapter: a fractional chapter index is a slot failure
        // even when the model produced an empty call.
        if ("index" in allowed && "chapter" in allowed) {
            for (chapter in CHAPTER_WORD_REGEX.findAll(utterance)) {
                val number = NUMBER_REGEX.matchAt(utterance, chapter.range.last + 1) ?: continue
                val value = parseNumberPhrase(number.value)?.toDouble()
                if (value != null && value != value.toInt().toDouble()) return null
            }
        }
        val extracted = extractNumericSlots(tool, action, utterance)
        // A stated amount must be in range and integral for volume, or the whole repair
        // refuses — a produced value does not rescue it, and repair may not discard a
        // stated amount (recognition-pipeline.md "Slot extraction"). The stated magnitude is checked before the
        // direction branch, so a directionless utterance with an oversized amount also fails.
        // THE CEILING IS SCOPED TO ACTIONS THAT TAKE `delta`: seek_relative states seconds,
        // sleep add_time states minutes and set_speed states a level — amounts far past the
        // speed bound that are perfectly valid for their own params. Gating them here refused
        // commands repair must accept.
        if ("delta" in allowed) {
            namedDeltaValue(utterance)?.let { (magnitude, sign) ->
                val oversized = !inDeltaBound(tool, magnitude)
                // A directed fractional volume amount is refused; a directionless one binds
                // nothing (the magnitude binding's integral check keeps the produced value).
                val directedFractionalVolume =
                    sign != 0 && tool == "volume" && magnitude != kotlin.math.floor(magnitude)
                if (oversized || directedFractionalVolume) return null
            }
        }
        val out = params.toMutableMap()
        if ("delta" in allowed) {
            // Normalize the produced value before any repair step. A string is coerced
            // (non-numeric omitted); bool, list, object, NaN, Infinity and overflowing
            // numbers count as omitted — never crash, never coerce into a value. A
            // produced value outside the tool's magnitude bound is invalid too and
            // supplies neither an amount nor a sign (recognition-pipeline.md "Slot extraction"): the call is treated
            // as lacking delta, so the normal adjust rule applies.
            when (val produced = out["delta"]) {
                is String -> {
                    val coerced = produced.trim().toDoubleOrNull()
                    // A quoted non-finite ("-Infinity", "nan") coerces but is still omitted.
                    if (coerced == null || !coerced.isFinite() || !inDeltaBound(tool, coerced)) {
                        out.remove("delta")
                    } else {
                        out["delta"] = coerced
                    }
                }

                is Number -> {
                    val d = produced.toDouble()
                    if (!d.isFinite() || !inDeltaBound(tool, d)) out.remove("delta")
                }

                else -> if (produced != null) out.remove("delta")
            }
            // Zero carries neither direction nor magnitude: treat it as omitted.
            if ((out["delta"] as? Number)?.toDouble() == 0.0) out.remove("delta")
        }
        for ((key, rawValue) in extracted) {
            if (key !in allowed) continue
            // A value outside the slot's bound is skipped, never narrowed or clamped:
            // the call then fails its required-slot check and defers.
            if (!inConstraint(key, rawValue, tool)) continue
            var value: Any = when {
                tool == "volume" && key == "delta" -> (rawValue as Number).toDouble().toInt()
                paramType(key) == "int" -> (rawValue as Number).toDouble().toInt()
                paramType(key) == "float" -> (rawValue as Number).toDouble()
                else -> rawValue as Any
            }
            val existing = out[key]
            when (key) {
                "delta_seconds", "delta", "position_seconds" -> {
                    // Preserve a non-zero produced sign; repair may correct a magnitude but
                    // must never flip sign. An absent or zero value fills from the utterance.
                    val existingNumber = existing as? Number
                    val extractedNumber = (value as Number).toDouble()
                    out[key] = when {
                        existingNumber == null || existingNumber.toDouble() == 0.0 -> value

                        else -> {
                            val magnitude = kotlin.math.abs(extractedNumber)
                            if (existingNumber.toDouble() < 0) -magnitude else magnitude
                        }
                    }
                }

                else -> {
                    // Other numeric slots carry no produced value to preserve: the
                    // constrained extraction value (already int/float coerced) binds.
                    out[key] = value
                }
            }
        }
        if ("delta" in allowed) {
            // A stated amount only corrects the magnitude of a non-zero produced delta,
            // keeping its sign — and only when the corrected value passes validation
            // (non-zero, in-range, integral for volume). An invalid amount leaves the
            // produced value.
            val current = out["delta"] as? Number
            val amount = extractNamedAmount(utterance)
            if (current != null && amount != null) {
                val corrected = if (current.toDouble() < 0) -amount else amount
                val inRange = corrected != 0.0 && inDeltaBound(tool, corrected)
                val integral = tool != "volume" || corrected == kotlin.math.floor(corrected)
                if (inRange && integral) {
                    // Volume delta is an integer slot even though the shared range is float.
                    out["delta"] = if (tool == "volume") corrected.toInt() else corrected
                }
            }
        }
        if ("delta" in allowed && "delta" !in out) {
            // Direction-only adjust requests take the signed default step (±2 volume,
            // ±0.25 speed); the sign comes from the utterance, never guessed. No stated
            // direction stays a slot failure.
            val default = defaultAdjustDelta(tool, utterance)
            if (default != null) out["delta"] = default
        }
        return out
    }

    private fun extractNumericSlots(tool: String, action: String, utterance: String): Map<String, Any?> {
        val allowed = allowedParams(tool, action)
        val out = mutableMapOf<String, Any?>()
        if ("position_seconds" in allowed) {
            extractPositionSeconds(utterance)?.let { out["position_seconds"] = it }
        }
        if ("delta_seconds" in allowed) {
            extractDeltaSeconds(utterance)?.let { out["delta_seconds"] = it }
        }
        if ("minutes" in allowed) {
            extractMinutes(utterance)?.let { out["minutes"] = it }
        }
        if ("speed" in allowed) {
            extractSpeed(utterance)?.let { out["speed"] = it }
        }
        if ("volume" in allowed) {
            extractVolume(utterance)?.let { out["volume"] = it }
        }
        if ("delta" in allowed) {
            extractNamedDelta(tool, utterance)?.let { out["delta"] = it }
        }
        if ("index" in allowed) {
            extractChapterIndex(utterance)?.let { out["index"] = it }
        }
        return out
    }

    // ---- Slot value constraints (core PARAM_VALUE_CONSTRAINTS) ----

    private fun paramType(key: String): String? = PARAM_TYPES[key]

    private val PARAM_TYPES = mapOf(
        "speed" to "float",
        "delta" to "float",
        "volume" to "int",
        "delta_seconds" to "int",
        "position_seconds" to "int",
        "minutes" to "int",
        "index" to "int",
    )

    private val PARAM_BOUNDS = mapOf(
        "speed" to Pair(0.5, 5.0),
        "delta" to Pair(-100.0, 100.0),
        "volume" to Pair(0.0, 100.0),
        "delta_seconds" to Pair(-3600.0, 3600.0),
        "position_seconds" to Pair(-3600.0, 43200.0),
        "minutes" to Pair(1.0, 1440.0),
        "index" to Pair(0.0, 1000.0),
    )

    /** The adjust bounds on top of the shared delta range: ≤100 volume, ≤4.5 speed. */
    private fun adjustBound(tool: String): Double? = when (tool) {
        "volume" -> 100.0
        "effects" -> 4.5
        else -> null
    }

    private fun inConstraint(key: String, value: Any?, tool: String?): Boolean {
        val type = paramType(key) ?: return true
        val number = value as? Number ?: return false
        if (!number.toDouble().isFinite()) return false
        PARAM_BOUNDS[key]?.let { bound ->
            val v = number.toDouble()
            if (v < bound.first || v > bound.second) return false
        }
        if (key == "delta") {
            tool?.let { t -> adjustBound(t)?.let { if (kotlin.math.abs(number.toDouble()) > it) return false } }
        }
        return true
    }

    /** Spoken quantities must pass their slot constraints at the extraction boundary. */
    private fun numericSlotsSupported(tool: String, slots: Map<String, Any?>): Boolean {
        for ((key, value) in slots) {
            val integer = paramType(key) == "int" || (tool == "volume" && key == "delta")
            if (integer) {
                val number = value as? Number ?: return false
                if (number.toDouble() != kotlin.math.floor(number.toDouble())) return false
            }
            if (!inConstraint(key, value, tool)) return false
        }
        return true
    }

    // ---- Required slots (core tool_contracts has_required_params) ----

    private val OPTIONAL_PARAM_ACTIONS = setOf(
        "playback" to "seek_relative",
        "sleep" to "add_time",
        "chapter" to "open_link",
        "bookmark" to "add",
        "stats_query" to "listening_time",
        "stats_query" to "top_podcasts",
        "stats_query" to "episodes_finished",
        "stats_query" to "new_episodes",
    )

    private fun hasRequiredParams(tool: String, action: String, params: Map<String, Any?>): Boolean {
        val allowed = allowedParams(tool, action)
        val required = if ((tool to action) in OPTIONAL_PARAM_ACTIONS) emptySet() else allowed
        for (key in required) {
            val value = params[key]
            if (value == null || value == "") return false
        }
        return true
    }

    // ---- Transcript-only numeric extractors (parity with core extract_call) ----

    // The period a stats query asks about (core _PERIOD_PATTERNS, first match wins).
    private val PERIOD_PATTERNS = listOf(
        Regex("""\bthis (?:current\s+)?week\b""", RegexOption.IGNORE_CASE) to "this week",
        Regex("""\bthis (?:current\s+)?month\b""", RegexOption.IGNORE_CASE) to "this month",
        Regex("""\btoday\b""", RegexOption.IGNORE_CASE) to "today",
        Regex("""\ball time\b""", RegexOption.IGNORE_CASE) to "all time",
        Regex("""\boverall\b""", RegexOption.IGNORE_CASE) to "all time",
        Regex("""\bever\b""", RegexOption.IGNORE_CASE) to "all time",
        Regex("""\bin total\b""", RegexOption.IGNORE_CASE) to "all time",
        Regex("""\bacross all\b""", RegexOption.IGNORE_CASE) to "all time",
        Regex("""\btotal[.?!]?$""", RegexOption.IGNORE_CASE) to "all time",
    )

    private fun matchedPeriod(utterance: String): String? = PERIOD_PATTERNS.firstOrNull { (pattern, _) -> pattern.containsMatchIn(utterance) }?.second

    private fun extractMinutes(utterance: String): Double? {
        val clause = durationClause(utterance)
        val pairs = durationPairs(clause)
        if (pairs.isEmpty()) return null
        var total = 0.0
        for ((value, unit) in pairs) total += toMinutes(value, unit)
        return if (total == 0.0) null else total
    }

    private fun toMinutes(value: Number, unit: String): Double = when {
        unit.startsWith("hour") || unit in setOf("hr", "hrs") -> value.toDouble() * 60
        unit.startsWith("sec") -> value.toDouble() / 60
        else -> value.toDouble()
    }

    private fun extractSpeed(utterance: String): Double? {
        val lower = utterance.lowercase()
        ATTACHED_X_REGEX.find(lower)?.let { return it.groupValues[1].toDouble() }
        for (match in iterNumbers(utterance)) {
            if (quantityContextAt(utterance, match.range.last + 1) in setOf("duration", "level")) continue
            val value = parseNumberPhrase(match.value)?.toDouble() ?: continue
            val after = lower.substring((match.range.last + 1).coerceAtMost(lower.length)).trimStart()
            if (after.startsWith("x") || after.startsWith("times")) return value
            if (value in 0.5..5.0 && (value != kotlin.math.floor(value) || lower.contains("speed"))) return value
        }
        if (MAX_SPEED_REGEX.containsMatchIn(lower)) return 5.0
        if (NORMAL_SPEED_REGEX.containsMatchIn(lower)) return 1.0
        return null
    }

    private fun extractVolume(utterance: String): Double? {
        // Core _extract_volume reads the FIRST in-range number: the correction and
        // alternatives rules have already collapsed the utterance to the value that counts,
        // so an amount belonging to a later command ("volume to 5 then skip ten" is 5, the
        // "ten" is the seek's) never wins.
        for (match in iterNumbers(utterance)) {
            if (quantityContextAt(utterance, match.range.last + 1) in setOf("duration", "rate")) continue
            val value = parseNumberPhrase(match.value)?.toDouble() ?: continue
            if (value in 0.0..100.0) return value
        }
        return null
    }

    // An absolute position stated as a count of minutes ("go to minute ten", "go to minute
    // ten thirty", "go to minute 1.5"): minutes and an optional sub-unit of seconds.
    // One spelled number for a minute position: tens ("thirty"), a tens+ones pair
    // ("thirty five"), a small word, or a digit sequence spoken one at a time ("one oh five").
    private val NUM_FOR_POSITIONS = "(?:" +
        "(?:twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety)(?:[\\s-](?:one|two|three|four|five|six|seven|eight|nine))?" +
        "|\\d+(?:\\.\\d+)?" +
        "|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|zero|oh" +
        ")"
    private val MINUTE_N_REGEX = Regex(
        // "minute one oh five" reads the "oh" as the zero of the seconds part: 1 m 5 s.
        """\bminutes?\s+($NUM_FOR_POSITIONS)(?:\s+(?:oh|zero)\s+(one|two|three|four|five|six|seven|eight|nine)|\s+($NUM_FOR_POSITIONS))?\b""",
        RegexOption.IGNORE_CASE,
    )

    private fun minuteNPosition(utterance: String): Double? {
        val m = MINUTE_N_REGEX.find(utterance) ?: return null
        val minutes = parseNumberPhrase(m.groupValues[1])?.toDouble() ?: return null
        val subText = m.groupValues[2].takeIf { it.isNotEmpty() } ?: m.groupValues[3]
        val sub = subText.takeIf { it.isNotEmpty() }?.let { parseNumberPhrase(it)?.toDouble() } ?: 0.0
        // A minute-N count is only an absolute position when a preposition introduces it
        // ("go to minute ten"); "the ten minute thirty mark" is handled by the unit reading
        // below and would otherwise be counted twice.
        val before = utterance.substring(0, m.range.first).trimEnd().lowercase()
        if (!Regex("""\b(?:to|at|for|on|by)$""").containsMatchIn(before)) return null
        return minutes * 60.0 + sub
    }

    private fun extractPositionSeconds(utterance: String): Double? {
        // "the 2-minute mark" is a hyphenated unit; the duration pairs read words only.
        val utterance = utterance.replace(Regex("""\b(\d+)\s*-\s*(minute|minutes|second|seconds|hour|hours)\b""", RegexOption.IGNORE_CASE), "$1 $2")
        val lower = utterance.lowercase()
        if (RESTART_REGEX.containsMatchIn(lower)) return 0.0
        minuteNPosition(utterance)?.let { seconds ->
            return if (FROM_END_REGEX.containsMatchIn(lower)) -seconds else seconds
        }
        val seconds = secondsFromPairs(durationPairs(utterance)) ?: return null
        // "the ten minute thirty mark" is 630 through durationPairs directly: the bare-tail
        // rule (core main a2d0dbfa) lends the 30 the seconds unit there, so no second pass
        // here — it would count the seconds twice.
        if (FROM_END_REGEX.containsMatchIn(lower)) return -seconds
        return seconds
    }

    private fun extractChapterIndex(utterance: String): Int? {
        for (chapter in CHAPTER_WORD_REGEX.findAll(utterance)) {
            val number = NUMBER_REGEX.matchAt(utterance, chapter.range.last + 1)
            if (number != null) {
                val value = parseNumberPhrase(number.value)?.toDouble() ?: return null
                // "chapter 3.5" names no chapter: a fractional index is a slot failure,
                // never the floor of the number.
                if (value != value.toInt().toDouble()) return null
                return value.toInt()
            }
            val rest = utterance.substring(chapter.range.last + 1)
            ORDINAL_REGEX.matchAt(rest, 0)?.let { return ORDINALS[it.value.lowercase()] }
        }
        ORDINAL_CHAPTER_REGEX.find(utterance)?.let { return ORDINALS[it.groupValues[1].lowercase()] }
        return null
    }

    private val ATTACHED_X_REGEX = Regex("""(\d+(?:\.\d+)?)\s*x\b""")
    private val MAX_SPEED_REGEX = Regex("""\b(maximum|max(?:imum)? speed)\b""")
    private val NORMAL_SPEED_REGEX = Regex("""\bnormal speed\b""")
    private val RESTART_REGEX = Regex("""\b(restart|beginning|start of)\b""")
    private val FROM_END_REGEX = Regex("""\b((before|from)\s+(the\s+)?(end|last)|from the end)\b""")
    private val CHAPTER_WORD_REGEX = Regex("""\bchapter\s+""", RegexOption.IGNORE_CASE)
    private val ORDINAL_REGEX = Regex("""(?i)(?:twelfth|eleventh|tenth|ninth|eighth|seventh|sixth|fifth|fourth|third|second|first)\b""")
    private val ORDINAL_CHAPTER_REGEX = Regex(
        """(?i)\b(?:the\s+)?(twelfth|eleventh|tenth|ninth|eighth|seventh|sixth|fifth|fourth|third|second|first)\s+chapter\b""",
    )

    // Quantity for the alternatives/correction rules: the amount words only; the unit
    // stays where it is spoken so repeated-unit alternatives keep their last unit.
    private const val QTY = "(?:\\d+|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety|couple|half|quarter)"
    private val QTY_UNIT_CONTEXT = Regex(
        """\s*(?:of\s+)?(?:more\s+)?(?:seconds?|secs?|minutes?|mins?|hours?|hrs?|percent|%|speed|volume|chapters?)\b""",
        RegexOption.IGNORE_CASE,
    )

    // Contrast phrasing names REJECTED values, not replacement requests: "twenty rather
    // than ten" is +20; the rejected quantity phrase goes.
    private val CONTRAST_REGEX = Regex(
        """\b(?:rather\s+than|instead\s+of)\s+(?:$QTY|an?)\b(?:$QTY_UNIT_CONTEXT.pattern)?""",
        RegexOption.IGNORE_CASE,
    )

    // Core _corrected_numeric_request: keep the command prefix and the last corrected
    // value. A bare numeric restatement ("skip ten, no, twenty seconds") re-attaches the
    // unit stated in the abandoned phrase; filler words do not change quantity ownership.
    // One amount rule, applied to the PARSED amount spans (the amountCandidates path —
    // word-bounded, decimal-aware, unit-attached), never to a second transcript regex.
    // Span grouping mirrors how a listener reads the amount words:
    // 1. Duration spans adjacent with only a unit word between them ("one minute thirty
    //    seconds") are ONE compound amount — their values sum.
    // 2. A self-correction names a rejected value; the amount that counts is the one AFTER
    //    the marker, so every compound before the last marker-with-a-restatement drops.
    // 3. Compounds joined by "or" are alternatives: the LAST stated amount wins; a unitless
    //    winner borrows the unit stated earlier ("skip ten seconds or twenty" → 20 s).
    // 4. Contrast phrasing ("rather than", "instead of") names REJECTED values, stripped
    //    first so it never reads as a correction.
    internal fun applyAmountRules(utterance: String): String {
        // The bare-tail unit lending happens before the amount rules read spans (core main
        // a2d0dbfa normalizes bare tails before the alternatives reduction): "two minutes ten
        // or thirty" then borrows "seconds" for the winner, not "minutes".
        val stripped = CONTRAST_REGEX.replace(normalizeBareTails(utterance), " ")
        val spans = amountSpans(stripped)
        if (spans.isEmpty()) return stripped

        // Compounds: consecutive duration spans separated by nothing but a unit word.
        val compounds = mutableListOf<MutableList<AmountSpan>>(mutableListOf(spans.first()))
        for (span in spans.drop(1)) {
            val prev = compounds.last().last()
            if (span.numberRange.first <= prev.valueRange.last) continue
            val between = stripped.substring(prev.valueRange.last + 1, span.numberRange.first)
            if (UNIT_ONLY_BETWEEN_REGEX.matches(between)) {
                compounds.last().add(span)
            } else {
                compounds.add(mutableListOf(span))
            }
        }

        // Alternatives: compounds whose gap is just "or" collapse to the last of the run.
        val altRuns = mutableListOf<MutableList<Int>>(mutableListOf(0))
        for (i in 1 until compounds.size) {
            val prevEnd = compounds[i - 1].last().valueRange.last
            if (compounds[i].first().numberRange.first <= prevEnd) continue
            val between = stripped.substring(prevEnd + 1, compounds[i].first().numberRange.first)
            if (OR_JOIN_REGEX.matches(between)) {
                altRuns.last().add(i)
            } else {
                altRuns.add(mutableListOf(i))
            }
        }

        // Correction: the kept amount is the first compound after the LAST correction
        // marker that is followed by a restatement; every earlier compound drops.
        var keepFrom = 0
        var markerStart = -1
        for (marker in CORRECTION_MARKER_REGEX.findAll(stripped).toList().reversed()) {
            val restatement = compounds.firstOrNull { it.first().numberRange.first > marker.range.last }
            if (restatement != null && restatement.first().numberRange.first - marker.range.last <= 30) {
                keepFrom = restatement.first().numberRange.first
                markerStart = marker.range.first
                break
            }
        }

        var result = stripped
        val blanked = mutableListOf<AmountSpan>()
        val rewritten = mutableListOf<Pair<IntRange, String>>()
        for (run in altRuns) {
            if (run.size < 2) continue // a lone amount is left exactly as spoken
            val winnerIndex = run.last()
            val winner = compounds[winnerIndex]
            if (compounds[winnerIndex].first().numberRange.first < keepFrom) continue
            val winnerSpan = winner.first().numberRange.first..winner.last().valueRange.last
            var replacement = stripped.substring(winnerSpan)
            if (winner.size == 1 && winner.last().unit == null) {
                // A SINGLE-SPAN unitless winner borrows the unit of the nearest abandoned
                // amount ("skip ten seconds or twenty" keeps "seconds"); a winner with its
                // own unit keeps what was spoken, and a multi-span compound winner never
                // borrows — its tail is kept as spoken ("skip two minutes or one minute
                // thirty" stays "one minute thirty", which core reads as 60; the planned
                // core bare-tail rule will make it 90, and this follows it then).
                val borrowed = run.take(winnerIndex).asReversed()
                    .firstOrNull { compounds[it].last().unit != null }
                    ?.let { compounds[it].last().unit }
                if (borrowed != null) replacement = replacement.trimEnd() + " " + borrowed
            }
            rewritten.add(winnerSpan to replacement)
            for (i in run) {
                if (i != winnerIndex) blanked.addAll(compounds[i])
            }
        }
        for (compound in compounds) {
            if (compound.first().numberRange.first < keepFrom && !blanked.contains(compound.first())) {
                blanked.addAll(compound)
            }
        }
        // The correction phrase itself ("no", "actually, make that") names the rejection,
        // not the amount: it goes with the abandoned value.
        val correctionGap = if (markerStart in 0 until keepFrom) markerStart until keepFrom else null
        // Apply high-to-low so ranges stay valid.
        for ((range, text) in rewritten.sortedByDescending { it.first.first }) {
            result = result.replaceRange(range.first, range.last + 1, text)
        }
        val blankRanges = blanked.map { it.numberRange.first..it.valueRange.last }.toMutableList()
        correctionGap?.let { blankRanges.add(it.first..it.last - 1) }
        for (span in blankRanges.sortedByDescending { it.first }) {
            if (span.first < result.length) result = result.replaceRange(span.first, span.last + 1, " ")
        }
        return result
    }

    private fun IntRange.intersects(other: IntRange): Boolean = first <= other.last && other.first <= last

    private val CORRECTION_MARKER_REGEX = Regex(
        """\b(?:no|rather|instead|actually|sorry|make\s+that|no\s+wait|I\s+mean)\b""",
        RegexOption.IGNORE_CASE,
    )

    // An alternative may ride its unit word between the two amounts ("40 percent or 50
    // percent", "ten seconds or 20") — the last amount stated is the one acted on.
    private val OR_JOIN_REGEX = Regex("""\s*(?:(?:seconds?|secs?|minutes?|mins?|hours?|hrs?|percent\b|%)\s*)?(?:,\s*)?or\b\s*""")
    private val UNIT_ONLY_BETWEEN_REGEX = Regex("""\s*(?:(?:seconds?|secs?|minutes?|mins?|hours?|hrs?|percent|%)\b)?\s*""")

    /** One parsed amount: the number words plus the duration unit attached right after them. */
    private class AmountSpan(
        val numberRange: IntRange,
        val valueRange: IntRange,
        val unit: String?,
    )

    private fun amountSpans(text: String): List<AmountSpan> {
        val spans = iterNumbers(text).map { m ->
            val unitMatch = UNIT_REGEX.matchAt(text, m.range.last + 1)
            val unit = unitMatch?.groupValues[1]?.lowercase()
            val valueEnd = unitMatch?.range?.last ?: m.range.last
            AmountSpan(m.range, m.range.first..valueEnd, unit)
        }
        // A bare article before its unit is an amount of one ("a minute") — the same
        // reading the duration pairs use; it joins alternatives like any other span.
        val article = ARTICLE_UNIT_REGEX.findAll(text)
            .filter { a -> spans.none { s -> a.range.intersects(s.numberRange) } }
            .map { a -> AmountSpan(a.range, a.range, a.groupValues[1].lowercase()) }
        return (spans + article).sortedBy { it.numberRange.first }
    }

    // "when this ends, rewind ten seconds": an amount with a condition on when to act —
    // executing now ignores the condition. Sleep end-of-episode/end-of-chapter settings are
    // their own actions (cloud-owned), not conditions.
    // The condition rule (recognition-pipeline.md, "Slot extraction"): acting NOW ignores a WHEN trigger,
    // so the call defers. A trigger is a "when <clause>" that names WHEN to act, a stated
    // delay ("in ten minutes", "after the ads") on an action whose amount is not that delay,
    // or "after this <episode/chapter/...>" outside the queue, where the placement is the
    // slot. Not conditions: politeness phrases ("if you can", "when you get a chance", ...),
    // seek targets ("to when they talk about ..."), "where", and repetition ("once more").
    private val POLITENESS_REGEX = Regex(
        """\b(?:if you can|if possible|if you don'?t mind|if that'?s okay|when you get a chance)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val SEEK_TARGET_REGEX = Regex(
        """\b(?:jump|go|skip|rewind|fast\s+forward)?\s*(?:back\s+)?to\s+when\b""",
        RegexOption.IGNORE_CASE,
    )
    private val WHEN_TRIGGER_REGEX = Regex("""\b(when|as\s+soon\s+as|until|if)\b""", RegexOption.IGNORE_CASE)
    private val ONCE_TRIGGER_REGEX = Regex("""\bonce\b(?!\s*(?:more|again|twice))""", RegexOption.IGNORE_CASE)
    private val DELAY_REGEX = Regex(
        """\b(?:in|after)\s+(?:(?:a\s+)?(?:\d+(?:\.\d+)?|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|fifteen|twenty|thirty|forty|forty\s+five|fifty|sixty|ninety|couple\s+of|couple|half\s+an?|an?)\s*(?:seconds?|secs?|minutes?|mins?|hours?|hrs?)?|a\s+bit|a\s+while)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val AFTER_THIS_REGEX = Regex("""\bafter\s+this\b""", RegexOption.IGNORE_CASE)

    // Actions whose stated delay IS the slot, not a trigger: the sleep timer and "add time"
    // read "in ten minutes" as the value.
    private val DELAY_IS_SLOT = setOf("sleep" to "set", "sleep" to "add_time", "sleep" to "set_by_time")

    // Queue placement: "after this one" names the position in the queue.
    private val QUEUE_PLACEMENT = setOf("queue" to "add_top", "queue" to "add_bottom", "queue" to "add", "queue" to "move")

    private fun isCondition(utterance: String, tool: String, action: String): Boolean {
        if (tool == "queries" || tool == "cloud_route" || tool == "playback_query") return false
        // A read-only empty-call action has nothing a timing could spoil: "what comes after
        // this chapter" (playback query_next) answers with an empty call, not a refusal.
        // A slotless pause with a stated delay still defers.
        if (tool == "playback" && action.startsWith("query_")) return false
        val text = POLITENESS_REGEX.replace(utterance, " ")
        if (DELAY_IS_SLOT.contains(tool to action)) {
            // The delay is the value; only a "when"/"after this" trigger defers.
            if (WHEN_TRIGGER_REGEX.containsMatchIn(text) && SEEK_TARGET_REGEX.containsMatchIn(text).not()) return true
            return AFTER_THIS_REGEX.containsMatchIn(text)
        }
        if (QUEUE_PLACEMENT.contains(tool to action)) {
            // "after this one" is placement here; "when ..." still defers.
            if (SEEK_TARGET_REGEX.containsMatchIn(text)) return false
            return WHEN_TRIGGER_REGEX.containsMatchIn(text) || DELAY_REGEX.containsMatchIn(text)
        }
        // A hedge between the preposition and the amount ("in about ten minutes", "in half an
        // hour") does not make a stated delay any less a condition.
        if (HEDGE_REGEX.containsMatchIn(text) && Regex("""\b(?:in|after)\s+(?:about|around|roughly)\s+""").containsMatchIn(text)) return true
        if (WHEN_TRIGGER_REGEX.containsMatchIn(text) && !SEEK_TARGET_REGEX.containsMatchIn(text)) return true
        if (ONCE_TRIGGER_REGEX.containsMatchIn(text)) return true
        if (AFTER_THIS_REGEX.containsMatchIn(text)) return true
        return DELAY_REGEX.containsMatchIn(text)
    }

    private val FRACTION_AMOUNT_REGEX = Regex(
        """\b(one|two|three|a|an|\d+)?\s*(halves|half|quarters|quarter|thirds|third)\b""",
        RegexOption.IGNORE_CASE,
    )

    // "ten or so seconds" / "about ten seconds": a hedge keeps the amount.
    private val HEDGE_REGEX = Regex(
        """\b(?:about|around|roughly|or so|or thereabouts|or something)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val ORDINALS = mapOf(
        "first" to 1, "second" to 2, "third" to 3, "fourth" to 4, "fifth" to 5,
        "sixth" to 6, "seventh" to 7, "eighth" to 8, "ninth" to 9, "tenth" to 10,
        "eleventh" to 11, "twelfth" to 12,
    )

    /**
     * The signed adjust step the utterance states, if any. `delta` carries the direction, so the
     * sign must come from the utterance's direction words; the magnitude from a stated amount
     * ("by five", "half a point") or a level/step count. No direction words, no value.
     */
    private fun extractNamedDelta(tool: String, utterance: String): Number? {
        val (value, sign) = namedDeltaValue(utterance) ?: return null
        if (sign == 0) return null
        val signed = if (sign > 0) value else -kotlin.math.abs(value)
        // No Int narrowing here: an out-of-range or fractional stated amount must reach
        // the support gate and refuse the repair, never narrow into a wrong value.
        return signed
    }

    /** Adjust delta magnitude bound (recognition-pipeline.md "Slot extraction"): ≤100 volume, ≤4.5 speed, inclusive. */
    private fun inDeltaBound(tool: String, value: Double): Boolean = if (tool == "volume") kotlin.math.abs(value) <= 100.0 else kotlin.math.abs(value) <= 4.5

    /** The unsigned magnitude a directionless adjust utterance states, if any. */
    private fun extractNamedAmount(utterance: String): Double? = namedDeltaValue(utterance)?.let { kotlin.math.abs(it.first) }

    /** (magnitude, sign) from an adjust utterance; sign 0 = no stated direction. */
    private fun namedDeltaValue(utterance: String): Pair<Double, Int>? {
        val lower = utterance.lowercase()
        val negative = NEGATIVE_DELTA_REGEX.containsMatchIn(lower)
        val positive = POSITIVE_DELTA_REGEX.containsMatchIn(lower)
        val value: Double = when {
            HALF_A_POINT_REGEX.containsMatchIn(lower) -> 0.5

            else -> {
                var parsed: Double? = null
                BY_REGEX.find(lower)?.let { byMatch ->
                    val rest = utterance.substring(byMatch.range.last + 1)
                    iterNumbers(rest).firstOrNull()?.let { parsed = parseNumberPhrase(it.value)?.toDouble() }
                }
                if (parsed == null) {
                    val step = STEP_REGEX.find(lower)
                    if (step != null) {
                        val nums = iterNumbers(utterance).filter { it.range.last <= step.range.first }
                        nums.lastOrNull()?.let { parsed = parseNumberPhrase(it.value)?.toDouble() }
                    }
                }
                if (parsed == null) {
                    // A stated amount may ride a unit ("10 percent", "0.5x") or sit next to
                    // the direction word ("down 7", "0.5 faster", "like 0.05").
                    UNIT_AMOUNT_REGEX.find(lower)?.let { parsed = it.groupValues[1].toDouble() }
                }
                if (parsed == null) {
                    ADJACENT_AMOUNT_REGEX.find(lower)?.let { m ->
                        parsed = m.groupValues.filter { g -> g.isNotEmpty() && g.toDoubleOrNull() != null }
                            .firstOrNull()?.toDouble()
                    }
                }
                if (parsed == null) {
                    // After the correction rule has collapsed the utterance, the surviving
                    // amount is the one that counts — even when the direction word is no
                    // longer adjacent to it ("volume up five, no, ten" → 10).
                    amountCandidates(utterance).lastOrNull()?.let { parsed = parseNumberPhrase(it.value)?.toDouble() }
                }
                if (parsed == null) {
                    // A stated fraction is an amount ("speed up a quarter" → 0.25,
                    // "speed up three quarters" → 0.75).
                    FRACTION_AMOUNT_REGEX.find(lower)?.let { m ->
                        val numerator = m.groupValues[1].takeIf { it.isNotEmpty() }
                            ?.let { parseNumberPhrase(it)?.toDouble() } ?: 1.0
                        val unitValue = when (m.groupValues[2].lowercase()) {
                            "half", "halves" -> 0.5
                            "quarter", "quarters" -> 0.25
                            else -> 1.0 / 3.0
                        }
                        parsed = numerator * unitValue
                    }
                }
                parsed ?: return null
            }
        }
        val sign = if (negative) {
            -1
        } else if (positive) {
            1
        } else {
            0
        }
        return if (sign == 0) value to 0 else (if (sign > 0) value else -kotlin.math.abs(value)) to sign
    }

    /** A direction-only utterance's signed default step: ±2 volume, ±0.25 speed. */
    private fun defaultAdjustDelta(tool: String, utterance: String): Number? {
        // A number that counts something ("episode 5") is not an adjustment amount, and does
        // not block the direction default.
        if (amountCandidates(utterance).isNotEmpty()) return null
        val lower = utterance.lowercase()
        val negative = DEFAULT_NEGATIVE_DELTA_REGEX.containsMatchIn(lower)
        val positive = DEFAULT_POSITIVE_DELTA_REGEX.containsMatchIn(lower)
        if (negative == positive) return null
        return when (tool) {
            "volume" -> if (negative) -2 else 2
            "effects" -> if (negative) -0.25 else 0.25
            else -> null
        }
    }

    /** Numbers an adjust utterance might state as its amount: excludes counted nouns. */
    private fun amountCandidates(utterance: String): List<MatchResult> = iterNumbers(utterance).filter { m ->
        val before = utterance.substring(0, m.range.first).lowercase()
        !COUNTING_WORD_BEFORE_REGEX.containsMatchIn(before) && !isCountedNounAfter(utterance, m.range.last + 1)
    }

    private val COUNTING_WORD_BEFORE_REGEX =
        Regex("""\b$COUNT_NOUN\s+\z""", RegexOption.IGNORE_CASE)

    // A number that counts things — before or after it — states no seek amount: "rewind two
    // chapters" and "skip ahead two episodes" are direction-only seeks, not ±2 seconds.
    private val COUNTING_NOUN_AFTER_REGEX =
        Regex("""^[\s-]*$COUNT_NOUN\b""", RegexOption.IGNORE_CASE)

    private fun isCountedNounAfter(utterance: String, start: Int): Boolean = start <= utterance.length && COUNTING_NOUN_AFTER_REGEX.containsMatchIn(utterance.substring(start))

    private fun iterNumbers(utterance: String): List<MatchResult> = NUMBER_REGEX.findAll(utterance).filter { m ->
        parseNumberPhrase(m.value) ?: return@filter false
        val isFractionWord = m.value.lowercase() in FRACTION_WORDS
        !(isFractionWord && quantityContextAt(utterance, m.range.last + 1) == null)
    }.toList()

    private val FRACTION_WORDS = setOf("half", "quarter", "halves", "quarters", "thirds", "couple")

    /** The unit context a quantity rides in: "duration", "rate" or "level" (core _QUANTITY_CONTEXT_RE). */
    private fun quantityContextAt(utterance: String, start: Int): String? {
        val match = QUANTITY_CONTEXT_REGEX.matchAt(utterance, start) ?: return null
        return when {
            match.groups["duration"] != null -> "duration"
            match.groups["rate"] != null -> "rate"
            match.groups["level"] != null -> "level"
            else -> null
        }
    }

    private val QUANTITY_CONTEXT_REGEX = Regex(
        """\s*(?:of\s+)?(?:an?\s+)?(?:more\s+)?((?<duration>seconds?|secs?|minutes?|mins?|hours?|hrs?)|(?<rate>times|speed|x)|(?<level>percent|percentage|points?|levels?|steps?))\b""",
        RegexOption.IGNORE_CASE,
    )
    private val NEGATIVE_DELTA_REGEX = Regex("""\b(down|drop|quieter|lower|slower|decrease|reduce|softer)\b""")
    private val POSITIVE_DELTA_REGEX = Regex("""\b(up|louder|faster|increase|higher|raise|speed up)\b""")
    private val DOWNISH_REGEX = Regex("""\b(down|decrease|slower|quieter)\b""")
    private val HALF_A_POINT_REGEX = Regex("""\bhalf a point\b""")
    private val BY_REGEX = Regex("""\bby\s+""")
    private val STEP_REGEX = Regex("""\b(?:levels?|steps?|notches?)\b""")
    private val UNIT_AMOUNT_REGEX = Regex("""(\d+(?:\.\d+)?)\s*(?:percent|%|x)\b""")
    private val ADJACENT_AMOUNT_REGEX = Regex(
        """\b(?:up|down|louder|quieter|faster|slower|increase|decrease|raise|reduce)\b\s*(?:by\s+)?(\d+(?:\.\d+)?)\b""" +
            """|(\d+(?:\.\d+)?)\s*(?:louder|quieter|faster|slower)\b""" +
            """|\b(?:like|about|around)\s+(\d+(?:\.\d+)?)\b""",
    )
    private val DEFAULT_NEGATIVE_DELTA_REGEX = Regex("""\b(down|drop|quieter|lower|slower|decrease|reduce|softer|too loud)\b""")
    private val DEFAULT_POSITIVE_DELTA_REGEX = Regex("""\b(up|louder|faster|increase|higher|raise|speed up|too quiet|too soft)\b""")

    private fun extractDeltaSeconds(utterance: String): Double? {
        // The amount is read from the duration clause only (core main a2d0dbfa): comma
        // segments up to and including the first duration-bearing one; a later clause is a
        // different statement, not more amount.
        val clause = durationClause(utterance)
        val lower = clause.lowercase()
        val pairs = durationPairs(clause)
        val seconds = if (pairs.isEmpty() && A_MINUTE_REGEX.containsMatchIn(lower)) {
            60.0
        } else {
            secondsFromPairs(pairs)
        } ?: run {
            // A bare number on a seek is seconds (core rule): "skip ten" → +10, the last
            // stated amount after the alternatives rule has collapsed the utterance.
            amountCandidates(clause).lastOrNull()?.let { parseNumberPhrase(it.value)?.toDouble() }
        } ?: return null
        return if (seekDirection(lower) == "backward") -seconds else seconds
    }

    private fun seekDirection(text: String): String? = when {
        BACK_REGEX.containsMatchIn(text) -> "backward"
        FORWARD_REGEX.containsMatchIn(text) -> "forward"
        else -> null
    }

    /**
     * When the model's call is incomplete for seek_relative, fill what is missing from the utterance.
     *
     * Rules from the shared fixture:
     * - **Direction predicted, no delta**: extract a delta if the utterance states one;
     *   otherwise keep the direction alone.
     * - **Delta present, no direction**: add none. The sign already carries the direction, and an
     *   utterance is not a second source for it — `"go back"` with `delta_seconds: -30` is
     *   returned unchanged.
     * - **Both absent**: extract the delta first; a direction is inferred from the wording only
     *   when the utterance states no amount at all. The two are alternatives, never paired —
     *   `"back that up a minute"` → `{delta_seconds: -60}`, `"go back"` → `{direction: backward}`.
     */
    private fun fillSeekRelativeDefault(
        tool: String,
        action: String,
        params: Map<String, Any?>,
        utterance: String,
    ): Map<String, Any?> {
        if (tool != "playback" || action != "seek_relative") return params

        val hasDelta = params.containsKey("delta_seconds")
        val hasDirection = params.containsKey("direction")

        // Direction present but no delta → extract delta from utterance.
        if (hasDirection && !hasDelta) {
            val extracted = extractDeltaSeconds(utterance)
            return extracted?.let { params + ("delta_seconds" to it) } ?: params
        }

        // Delta present but no direction → add none. The sign already carries the direction,
        // and an utterance that states an amount is not a second source for it (fixture:
        // "go back" with delta_seconds -30 repairs to exactly that, no direction).
        if (hasDelta && !hasDirection) return params

        // Both absent → extract the delta first, and only fall back to a direction from the
        // wording when the utterance states no amount at all: the two are alternatives, because
        // a stated amount already carries its direction in the sign (fixture: "back that up a
        // minute" repairs to {delta_seconds: -60}; "go back" has no amount and repairs to
        // {direction: backward}).
        if (!hasDelta && !hasDirection) {
            val extractedDelta = extractDeltaSeconds(utterance)
            val out = params.toMutableMap()
            if (extractedDelta != null) {
                out["delta_seconds"] = extractedDelta
            } else {
                extractDirectionFromUtterance(utterance)?.let { out["direction"] = it }
            }
            return out
        }

        return params
    }

    /** Infer direction ("backward" or "forward") from utterance wording. */
    private fun extractDirectionFromUtterance(utterance: String): String? {
        val lower = utterance.lowercase()
        return when {
            FORWARD_REGEX.containsMatchIn(lower) -> "forward"
            BACK_REGEX.containsMatchIn(lower) -> "backward"
            else -> null
        }
    }

    private val A_MINUTE_REGEX = Regex("""\ba\s+minute\b""")

    // One shared seek vocabulary (core main a2d0dbfa): every word any seek path matches
    // lives here, so the verb lists cannot fall behind the fixture.
    private const val SEEK_BACKWARD_PATTERN = "(?:back|backward|backwards|rewind|behind)"
    private const val SEEK_FORWARD_PATTERN = "(?:forward|forwards|ahead|advance|fast\\s*forward)"
    private val SEEK_VERB_REGEX = Regex(
        """\b(?:skip|jump|$SEEK_BACKWARD_PATTERN|$SEEK_FORWARD_PATTERN)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val BACK_REGEX = Regex("""\b$SEEK_BACKWARD_PATTERN\b""")
    private val FORWARD_REGEX = Regex("""\b$SEEK_FORWARD_PATTERN\b""")

    // ---- Core main a2d0dbfa: the duration clause, bare tails, the second-step refusal ----

    // The counting nouns in one place (core _COUNT_NOUN): the counted-noun guards and the
    // bare-tail lookahead all build from it, so the lists cannot fall behind each other.
    private const val COUNT_NOUN =
        "(?:episodes?|chapters?|books?|shows?|podcasts?|parts?|tracks?|percent|points?|levels?|steps?|times?|x|speed)"

    private val THEN_REGEX = Regex("""(?:[,.]?\s*(?:and\s+)?)\bthen\b""", RegexOption.IGNORE_CASE)

    /** True when the action's slots include a duration (the seeks' delta_seconds, the sleep timer's
     *  minutes): only those actions can hit a second-step utterance. */
    private fun readsDurations(tool: String, action: String): Boolean = allowedParams(tool, action).intersect(setOf("delta_seconds", "minutes")).isNotEmpty()

    private fun readsDeltaSeconds(tool: String, action: String): Boolean = "delta_seconds" in allowedParams(tool, action)

    /** True for a second step: a "then" (with or without "and", after a comma or a period, or
     *  bare) that comes after a stated duration and introduces another amount ("skip thirty
     *  seconds then two minutes"). A "then" before the first duration ("ok, then skip thirty
     *  seconds") or one that leads a command for a different slot ("then play episode two",
     *  "then turn the volume to 5", "pause, then resume") is not a second step: the first
     *  command stands. */
    private fun statesASecondStep(transcript: String, tool: String, action: String): Boolean {
        for (match in THEN_REGEX.findAll(transcript)) {
            val before = transcript.substring(0, match.range.first)
            val after = transcript.substring(match.range.last + 1)
            if (!statesDuration(before)) continue
            // A seek after "then" is a command of the seek's slot. When this call is not a
            // seek, whatever follows the "then" — even a stated duration — is that seek's
            // business, not more amount for this slot: the first command stands.
            if (!readsDeltaSeconds(tool, action) && SEEK_VERB_REGEX.containsMatchIn(after)) continue
            if (durationPairs(after).isNotEmpty() || continuesAmount(after)) return true
            // A "then" that leads another command for the SAME slot, where that command
            // states a bare amount ("skip thirty, then go back ten"), is also a second step:
            // one command per request, no guessing which one. Same slot means a delta_seconds
            // seek — the verb vocabulary is seek vocabulary, so the check only applies when
            // this call itself is a seek.
            if (readsDeltaSeconds(tool, action) && SEEK_VERB_REGEX.containsMatchIn(after) && hasBareAmount(after)) return true
        }
        return false
    }

    /** True when the text states an amount: a duration with a unit, or a bare amount ("skip ten
     *  then twenty"). The bare half is seek-verb only: a bare number that is not a seek's
     *  amount ("ok so 3 things, then skip thirty seconds", "at 10, then skip thirty seconds")
     *  is a lead-in, not a stated amount before the "then". */
    private fun statesDuration(text: String): Boolean = durationPairs(text).isNotEmpty() || statesBareAmount(text)

    private val NUMBER_WORDS = "(?:one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety|zero|oh)"
    private val DIGITS = "(?:one|two|three|four|five|six|seven|eight|nine|zero|oh)"

    // Core's _BASE_NUMBER / _QUANTITY, built once so every regex that reads an amount uses
    // the same vocabulary: digits, spelled words with their "point" decimals, couples and
    // fractions.
    private val BASE_NUMBER =
        "(?:\\d+(?:\\.\\d+)?|(?:$NUMBER_WORDS)(?:[-\\s](?:$DIGITS))?(?:\\s+point(?:\\s+$DIGITS)+)?)"
    private val QUANTITY =
        "(?:(?:a\\s+)?couple|$BASE_NUMBER\\s+(?:halves|quarters|thirds)|$BASE_NUMBER\\s+and\\s+(?:a\\s+)?(?:half|quarter)|(?:a\\s+)?(?:half|quarter)|$BASE_NUMBER)"

    private val CONTINUES_AMOUNT_REGEX = Regex(
        """(?:another\s+)?$BASE_NUMBER(?:\s+(?:seconds?|minutes?|hours?))?(?:\s+more)?""",
        RegexOption.IGNORE_CASE,
    )

    /** True when the text is just a bare amount — an optional "another", the number, an optional
     *  unit, an optional "more", and nothing else ("then twenty", "then another twenty
     *  seconds"). Only then does the amount borrow the earlier unit the way the alternatives
     *  rule reads it; a number inside a different command ("then play episode two") is not a
     *  second step. */
    private fun continuesAmount(text: String): Boolean = CONTINUES_AMOUNT_REGEX.matchEntire(text.trim(' ', '\t', '\r', '\n', ',', '.', '!', '?')) != null

    /** True when the segment states a number that is an amount, not a count ("skip ten" yes,
     *  "episode five" no). */
    private fun hasBareAmount(segment: String): Boolean = amountCandidates(segment).isNotEmpty()

    /** True when the segment holds the seek command and states a bare amount. Segments before
     *  the command's own segment never end the clause: a number in a lead-in ("at 10, skip
     *  thirty seconds") is not the amount. */
    private fun statesBareAmount(segment: String): Boolean = SEEK_VERB_REGEX.containsMatchIn(segment) && hasBareAmount(segment)

    // The bare-tail reader: a quantity in hours or minutes followed by a bare number that
    // carries no unit of its own and counts nothing (core _BARE_TAIL_RE). Seconds have no
    // smaller unit to lend, so they never match.
    // The bare-tail reader: a quantity — or a lone "a"/"an" — in hours or minutes followed
    // by a bare number that carries no unit of its own and counts nothing (core
    // _BARE_TAIL_RE). Seconds have no smaller unit to lend, so they never match.
    private val BARE_TAIL_REGEX = Regex(
        "(?<![A-Za-z])" +
            "(?:$QUANTITY|an?)" +
            "\\s*" +
            "((?:of\\s+)?(?:an?\\s+)?(?:more\\s+)?)" +
            "(hours?|hrs?|minutes?|mins?)\\b" +
            "(\\s+(?:and\\s+)?)" +
            "($BASE_NUMBER)(?!\\d)" +
            "(?!\\s*(?:of\\s+)?(?:an?\\s+)?(?:more\\s+)?(?:seconds?|secs?|minutes?|mins?|hours?|hrs?)\\b)" +
            "(?![-\\s]*$COUNT_NOUN\\b)",
        RegexOption.IGNORE_CASE,
    )

    /** A bare number right after a stated unit is the next smaller unit: "two minutes ten" is
     *  two minutes ten seconds, "one hour ten" is one hour ten minutes. A number that already
     *  carries a unit is not bare, and seconds have no smaller unit to lend. A number that
     *  counts something ("30 minutes 2 episodes") is not bare either. Idempotent: normalized
     *  text no longer matches. */
    private fun normalizeBareTails(utterance: String): String = BARE_TAIL_REGEX.replace(utterance) { m ->
        // Key on the unit's first letter so every spelling matches: h is hours (the smaller
        // unit is minutes), m is minutes (seconds).
        val smaller = when (m.groupValues[2].first().lowercaseChar()) {
            'h' -> "minutes"
            else -> "seconds"
        }
        m.value + " $smaller"
    }

    /** The command's duration clause: the comma-separated segments up to and including the
     *  first one that states a duration. A later clause is a different statement, not part of
     *  the amount ("rewind two minutes or thirty seconds, the intro is one minute long" seeks
     *  thirty seconds). Clauses before the amount still count ("when you get a chance, skip
     *  thirty seconds"). */
    private fun durationClause(utterance: String): String {
        // A "then" that leads a seek command starts that seek's clause, even without a comma:
        // "sleep in 30 minutes then skip ahead 2 minutes" is sleep 30. Only when this part
        // already states a duration, so the cut leaves an amount behind ("ok, then skip thirty
        // seconds" keeps its clause).
        val then = THEN_REGEX.find(utterance)
        var work = utterance
        if (then != null &&
            durationPairs(utterance.substring(0, then.range.first)).isNotEmpty() &&
            SEEK_VERB_REGEX.containsMatchIn(utterance.substring(then.range.last + 1))
        ) {
            work = utterance.substring(0, then.range.first)
        }
        val segments = work.split(",").filter { it.isNotBlank() }
        if (segments.size <= 1) return work
        val kept = mutableListOf<String>()
        var index = 0
        while (index < segments.size) {
            val segment = segments[index]
            kept.add(segment)
            val pairs = durationPairs(segment)
            // A bare number states an amount too ("skip ten, the intro is one minute long" is
            // +10): a seek's bare number is seconds, so it ends the clause like a stated
            // duration does.
            if (pairs.isEmpty() && !statesBareAmount(segment)) {
                index++
                continue
            }
            // A following segment that is only a duration in a smaller unit than the one just
            // stated continues the same amount, not a new statement: ASR commas often split a
            // compound ("skip one minute, thirty seconds" is 90). Anything else ends the
            // amount.
            val rank = mapOf('h' to 2, 'm' to 1, 's' to 0)
            var last = if (pairs.isNotEmpty()) rank[pairs.last().second.first()] ?: 0 else rank['s']!!
            while (index + 1 < segments.size) {
                val continuation = CONTINUATION_REGEX.matchAt(segments[index + 1], 0) ?: break
                val contRank = rank[continuation.groupValues[2].first().lowercaseChar()] ?: break
                if (contRank >= last) break
                kept.add(segments[index + 1])
                last = contRank
                index++
            }
            break
        }
        return kept.joinToString(",")
    }

    private val CONTINUATION_REGEX = Regex(
        """\s*(?:and\s+)?($QUANTITY|an?)\s*""" +
            """(?:of\s+)?(?:an?\s+)?(?:more\s+)?""" +
            """(seconds?|secs?|minutes?|mins?|hours?|hrs?)\b""",
        RegexOption.IGNORE_CASE,
    )

    private fun durationPairs(utterance: String): List<Pair<Number, String>> {
        // Normalize compound durations first ("two minutes and a half" -> "2.5 minutes",
        // "a minute and a half" -> "1.5 minutes"): a trailing fraction belongs to the
        // preceding unit, not a second duration (core _duration_pairs mixed_unit).
        val normalized = MIXED_DURATION_REGEX.replace(utterance) { m ->
            val whole = when (m.groupValues[1].lowercase()) {
                "a", "an" -> 1.0
                else -> parseNumberPhrase(m.groupValues[1])?.toDouble() ?: 0.0
            }
            val fraction = if (m.groupValues[3].lowercase() == "half") 0.5 else 0.25
            "${whole + fraction} ${m.groupValues[2]}"
        }
        // A bare number right after a stated unit is the next smaller unit (core main
        // a2d0dbfa _normalize_bare_tails): "two minutes ten" is two minutes ten seconds.
        val bareTailed = normalizeBareTails(normalized)
        // Quantity-unit pairs, plus a bare article before its unit as a quantity of one
        // ("an hour"; core _duration_pairs matches articles inline). A pair only when the
        // ranges do not overlap: "half an hour" is one pair, its article not a second one.
        val matches = mutableListOf<Triple<IntRange, Number, String>>()
        for (match in NUMBER_REGEX.findAll(bareTailed)) {
            val value = parseNumberPhrase(match.value) ?: continue
            val unitMatch = UNIT_REGEX.matchAt(bareTailed, match.range.last + 1) ?: continue
            matches.add(Triple(match.range.first..unitMatch.range.last, value, unitMatch.groupValues[1].lowercase()))
        }
        for (article in ARTICLE_UNIT_REGEX.findAll(bareTailed)) {
            val overlaps = matches.any { it.first.intersects(article.range) }
            if (!overlaps) matches.add(Triple(article.range, 1, article.groupValues[1].lowercase()))
        }
        matches.sortBy { it.first.first }
        return matches.map { it.second to it.third }
    }

    private val ARTICLE_UNIT_REGEX = Regex(
        """(?<![A-Za-z])(?:an?)\s+(?:of\s+)?(?:more\s+)?(seconds?|secs?|minutes?|mins?|hours?|hrs?)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val MIXED_DURATION_REGEX = Regex(
        """(?<![A-Za-z])(\d+(?:\.\d+)?|(?:twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety)(?:[-\s](?:one|two|three|four|five|six|seven|eight|nine))?|(?:one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|zero|oh)|an?)\s+(seconds?|secs?|minutes?|mins?|hours?|hrs?)\s+and\s+(?:a\s+)?(half|quarter)\b(?!\s+(?:(?:of\s+)?an?\s+)?(?:seconds?|secs?|minutes?|mins?|hours?|hrs?)\b)""",
        RegexOption.IGNORE_CASE,
    )

    private fun secondsFromPairs(pairs: List<Pair<Number, String>>): Double? {
        if (pairs.isEmpty()) return null
        var total = 0.0
        for ((value, unit) in pairs) {
            total += toSeconds(value, unit)
        }
        return total
    }

    private fun toSeconds(value: Number, unit: String): Double {
        return when {
            unit.startsWith("hour") || unit in setOf("hr", "hrs") -> value.toDouble() * 3600
            unit.startsWith("min") -> value.toDouble() * 60
            else -> value.toDouble()
        }
    }

    // Number regex: digits, fraction/compound quantities, and number words. The fraction
    // branch comes BEFORE the plain word branch so "five halves" is not parsed as "five";
    // digits ride an attached unit ("10minutes"); number words stay word-bounded so
    // "listen" never matches "ten" (core _NUMBER_RE quantity alternatives).

    private val NUMBER_REGEX = Regex(
        // Order matters: compound quantities (plural fractions, "X and a half", "X point Y")
        // must match before their plain-word prefixes. Digits ride an attached unit
        // ("10minutes"); number words stay word-bounded so "listen" never matches "ten".
        """(?<![.\w])(?:\d+(?:\.\d+)?)|\b(?:(?:(?:$NUMBER_WORDS|\d+)(?:\s+(?:halves|quarters|thirds))|(?:(?:$NUMBER_WORDS|\d+)|an?)(?:\s+and\s+(?:a\s+)?(?:half|quarter))|(?:a\s+)?(?:half|quarter)|(?:couple)|(?:$NUMBER_WORDS(?:[-\s](?:$DIGITS))?(?:\s+point(?:\s+$DIGITS)+))|point(?:\s+$DIGITS)+)|(?:twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety)(?:[-\s](?:one|two|three|four|five|six|seven|eight|nine))?|(?:one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|zero|oh))\b""",
        RegexOption.IGNORE_CASE,
    )
    private val UNIT_REGEX = Regex(
        """\s*(?:of\s+)?(?:an?\s+)?(?:more\s+)?(seconds?|secs?|minutes?|mins?|hours?|hrs?)\b""",
        RegexOption.IGNORE_CASE,
    )

    private fun parseNumberPhrase(text: String): Number? {
        val raw = text.trim().lowercase().replace("-", " ")
        raw.toIntOrNull()?.let { return it }
        raw.toDoubleOrNull()?.let { return it }
        if (raw == "couple" || raw == "a couple") return 2
        PLURAL_FRACTION_REGEX.matchEntire(raw)?.let { m ->
            val numerator = parseNumberPhrase(m.groupValues[1]) ?: return null
            return when (m.groupValues[2]) {
                "halves" -> numerator.toDouble() / 2
                "quarters" -> numerator.toDouble() / 4
                else -> numerator.toDouble() / 3
            }
        }
        COMPOUND_FRACTION_REGEX.matchEntire(raw)?.let { m ->
            val whole = m.groupValues[1].takeIf { it.isNotEmpty() }?.let { parseNumberPhrase(it) } ?: 0
            return whole.toDouble() + if (m.groupValues[2] == "half") 0.5 else 0.25
        }
        val parts = raw.split(Regex("\\s+"))
        if ("point" in parts) {
            val idx = parts.indexOf("point")
            val left = if (idx > 0) parseWholeWords(parts.subList(0, idx)) ?: return null else 0
            if (idx + 1 >= parts.size) return null
            // Assemble the digit sequence positionally, not arithmetically.
            var fracValue = 0.0
            var scale = 1.0
            for (part in parts.subList(idx + 1, parts.size)) {
                val digit = ONES_1_9[part] ?: if (part == "zero" || part == "oh") 0 else return null
                fracValue += digit / (10 * scale)
                scale *= 10
            }
            val value = left + fracValue
            return if (value == value.toInt().toDouble()) value.toInt() else value
        }
        parseWholeWords(parts)?.let { return it }
        return null
    }

    /** Whole spelled words ("twenty", "twenty five") or null. */
    private fun parseWholeWords(parts: List<String>): Int? {
        if (parts.size == 2 && parts[0] in TENS && parts[1] in ONES_1_9) {
            return TENS.getValue(parts[0]) + ONES_1_9.getValue(parts[1])
        }
        if (parts.size == 1) {
            return ONES[parts[0]] ?: TENS[parts[0]]
        }
        // A digit sequence spoken one at a time ("one oh five" → 105, "two five" → 25).
        if (parts.size >= 2 && parts.all { it == "oh" || it in ONES_1_9 }) {
            var value = 0
            for (part in parts) {
                val digit = if (part == "oh") 0 else ONES_1_9.getValue(part)
                value = value * 10 + digit
            }
            return value
        }
        return null
    }

    private val PLURAL_FRACTION_REGEX = Regex("""(.+) (halves|quarters|thirds)""")
    private val COMPOUND_FRACTION_REGEX = Regex("""(?:(.+) and )?(?:a )?(half|quarter)""")

    private val ONES = mapOf(
        "zero" to 0, "oh" to 0, "one" to 1, "two" to 2, "three" to 3, "four" to 4,
        "five" to 5, "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10,
        "eleven" to 11, "twelve" to 12, "thirteen" to 13, "fourteen" to 14, "fifteen" to 15,
        "sixteen" to 16, "seventeen" to 17, "eighteen" to 18, "nineteen" to 19,
    )
    private val ONES_1_9 = ONES.filterKeys { it in setOf("one", "two", "three", "four", "five", "six", "seven", "eight", "nine") }
    private val TENS = mapOf(
        "twenty" to 20,
        "thirty" to 30,
        "forty" to 40,
        "fifty" to 50,
        "sixty" to 60,
        "seventy" to 70,
        "eighty" to 80,
        "ninety" to 90,
    )

    private val QUEUE_TITLE_REGEX = Regex(
        """^(?:play|add|move|queue)\s+([A-Za-z0-9'’ &.-]+?)\s+(?:to\s+the\s+queue\s+)?(?:after\s+(?:this|the)\s+(?:one|current\s+one|current\s+episode|episode)|to\s+the\s+queue|before\s+this)\s*$""",
        RegexOption.IGNORE_CASE,
    )

    private fun repairStringParams(
        tool: String,
        action: String,
        params: Map<String, Any?>,
        utterance: String,
    ): Map<String, Any?> {
        val quotes = quotedSpans(utterance)
        val allowed = allowedParams(tool, action)
        val out = params.toMutableMap()
        if (action == "provide_slot" && "value" in allowed) {
            repairProvideSlotValue(out, utterance, quotes)
        }
        for (key in out.keys.toList()) {
            if (key !in STRING_KEYS) continue
            val value = out[key] as? String ?: continue
            repairOneString(key, value, utterance, quotes)?.let { out[key] = it }
        }
        // Missing string slots fill from what the utterance states (core _fill_missing_string):
        // the bare quoted name, no quote characters — a search on "'The Daily'" would miss it.
        for (key in allowed) {
            if (key !in STRING_KEYS || key in out || key == "request") continue
            when {
                key == "query" && quotes.isNotEmpty() -> out[key] = quotes.last()

                key in setOf("episode", "podcast") && quotes.isNotEmpty() -> out[key] = quotes[0]

                // A stats query's period is a phrase from the utterance ("this week").
                key == "period" -> matchedPeriod(utterance)?.let { out[key] = it }

                // Bookmark rename states its two quoted spans in order: "rename 'Intro' to
                // 'Key point'" → ref Intro, title Key point.
                key in setOf("ref", "title") && tool == "bookmark" && quotes.isNotEmpty() -> {
                    when {
                        key == "ref" -> out[key] = quotes[0]
                        quotes.size >= 2 -> out[key] = quotes[1]
                    }
                }

                key == "episode" && tool == "queue" && out[key] == null -> {
                    // The queue's title fill is narrow and start-anchored: the words between
                    // the leading verb and the placement clause are the episode name, unless
                    // they are a pronoun — "play \"The Daily\" after this one" fills, while
                    // "play this after this one" and "can you play ..." do not.
                    QUEUE_TITLE_REGEX.matchAt(utterance, 0)?.let { m ->
                        val title = m.groupValues[1].trim()
                        if (!title.lowercase().matches(Regex("""(this|it|that|them|one)"""))) out[key] = title
                    }
                }
            }
        }
        return out
    }

    private fun repairProvideSlotValue(
        params: MutableMap<String, Any?>,
        utterance: String,
        quotes: List<String>,
    ) {
        when (params["slot"]) {
            "title" -> {
                if (quotes.isNotEmpty()) {
                    params["value"] = quotes.last()
                } else {
                    val cleaned = utterance.trim().trimEnd('.', '?', '!', ' ')
                    if (cleaned.isNotEmpty()) {
                        params["value"] = cleaned
                    }
                }
            }

            "ref" -> {
                if (THIS_ONE_REGEX.containsMatchIn(utterance)) {
                    params["value"] = "this"
                }
            }
        }
    }

    private val THIS_ONE_REGEX = Regex("""\bthis one\b""", RegexOption.IGNORE_CASE)

    private fun repairOneString(
        key: String,
        value: String,
        utterance: String,
        quotes: List<String>,
    ): String? {
        val cleaned = collapseRepetition(value.trim())
        if (key == "title" && quotes.isNotEmpty()) {
            val quote = quotes.last()
            if (looksGarbled(cleaned) || isBrokenCopy(cleaned, quote)) {
                return quote
            }
        }
        if (key in setOf("title", "value", "ref") && quotes.isNotEmpty()) {
            val quote = quotes.singleOrNull() ?: quotes.last()
            if (isBrokenCopy(cleaned, quote)) {
                return quote
            }
        }
        return if (cleaned != value) cleaned else null
    }

    internal fun quotedSpans(utterance: String): List<String> {
        val spans = mutableListOf<String>()
        DOUBLE_QUOTE_REGEX.findAll(utterance).forEach { match ->
            spans.add(match.groupValues[1])
        }
        var index = 0
        while (index < utterance.length) {
            if (utterance[index] != '\'') {
                index++
                continue
            }
            val prev = utterance.getOrNull(index - 1)
            val next = utterance.getOrNull(index + 1)
            if (prev?.isLetter() == true && next?.isLetter() == true) {
                index++
                continue
            }
            var cursor = index + 1
            val buffer = StringBuilder()
            var closed = false
            while (cursor < utterance.length) {
                if (utterance.startsWith("'n'", cursor, ignoreCase = true)) {
                    buffer.append(utterance.substring(cursor, cursor + 3))
                    cursor += 3
                    continue
                }
                val char = utterance[cursor]
                if (char != '\'') {
                    buffer.append(char)
                    cursor++
                    continue
                }
                val prevChar = utterance.getOrNull(cursor - 1)
                val nextChar = utterance.getOrNull(cursor + 1)
                if (prevChar?.lowercaseChar() == 'n' && nextChar?.lowercaseChar() == 't') {
                    buffer.append('\'')
                    cursor++
                    continue
                }
                if (prevChar?.isLetter() == true && nextChar?.isLetter() == true) {
                    buffer.append('\'')
                    cursor++
                    continue
                }
                if (buffer.toString().trim().length >= 3) {
                    spans.add(buffer.toString())
                }
                index = cursor + 1
                closed = true
                break
            }
            if (!closed) break
        }
        return spans
    }

    private val DOUBLE_QUOTE_REGEX = Regex(""""([^"]{1,80})"""")

    internal fun looksGarbled(value: String?): Boolean {
        if (value.isNullOrBlank()) return true
        val text = value.trim()
        if (text.equals("none", ignoreCase = true) || text.equals("null", ignoreCase = true)) return true
        if (WAIT_LOOP_REGEX.containsMatchIn(text)) return true
        if (WORD_REPEAT_REGEX.containsMatchIn(text)) return true
        val collapsed = collapseRepetition(text)
        return text.length >= 20 && collapsed.length < text.length * 0.8
    }

    private val WAIT_LOOP_REGEX = Regex("""\bwait(?:[\s,]+wait){2,}\b""", RegexOption.IGNORE_CASE)

    internal fun isBrokenCopy(pred: String, target: String): Boolean {
        if (pred.isBlank() || target.isBlank()) return false
        val predLower = pred.trim().lowercase()
        val targetLower = target.trim().lowercase()
        if (predLower == targetLower) return false
        if (predLower.length >= 6 && targetLower.startsWith(predLower) && targetLower.length > predLower.length + 1) {
            return true
        }
        val ratio = sequenceSimilarity(predLower, targetLower)
        if (ratio >= 0.78) return true
        if (ratio >= 0.62 && shareContentToken(predLower, targetLower)) return true
        return editDistance(predLower, targetLower) <= maxOf(2, targetLower.length / 8)
    }

    private fun shareContentToken(left: String, right: String): Boolean {
        val stop = setOf(
            "the", "a", "an", "of", "and", "to", "in", "for", "on",
            "episode", "from", "that", "this",
        )
        val tokenRegex = Regex("[A-Za-z0-9']+")
        val leftTokens = tokenRegex.findAll(left).map { it.value.lowercase() }
            .filter { it !in stop && it.length >= 4 }.toSet()
        val rightTokens = tokenRegex.findAll(right).map { it.value.lowercase() }
            .filter { it !in stop && it.length >= 4 }.toSet()
        return leftTokens.intersect(rightTokens).isNotEmpty()
    }

    private fun sequenceSimilarity(left: String, right: String): Double {
        if (left == right) return 1.0
        val maxLen = maxOf(left.length, right.length)
        if (maxLen == 0) return 1.0
        return 1.0 - editDistance(left, right).toDouble() / maxLen
    }

    private fun editDistance(left: String, right: String): Int {
        if (left == right) return 0
        if (left.isEmpty()) return right.length
        if (right.isEmpty()) return left.length
        var prev = IntArray(right.length + 1) { it }
        for (i in left.indices) {
            val current = IntArray(right.length + 1)
            current[0] = i + 1
            for (j in right.indices) {
                val cost = if (left[i] == right[j]) 0 else 1
                current[j + 1] = minOf(
                    prev[j + 1] + 1,
                    current[j] + 1,
                    prev[j] + cost,
                )
            }
            prev = current
        }
        return prev[right.length]
    }
}
