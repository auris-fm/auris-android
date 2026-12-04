package au.com.shiftyjelly.pocketcasts.voicecontrol.tts

/**
 * Language-tag → local-voice resolution (spec tts.md §Language Mapping).
 *
 * `speak()` receives the language of the text itself, never the routing
 * language. The local engine matches on the primary language subtag
 * (`de-AT` speaks German). Chinese tags are aliased explicitly before
 * matching, because locale tags and recognition tags differ.
 */
object TtsVoiceMapping {

    /** Languages the Supertonic 3 model voices (spec tts.md §Model and hosting). */
    val SUPERTONIC_LANGUAGES: Set<String> = setOf("en", "de", "es", "fr", "ja", "ko")

    /**
     * The Chinese model slot (Mandarin + Cantonese through one model, per
     * spec) is deliberately OPEN: the model is not chosen yet, so the alias
     * table below is final but no engine can serve these languages until a
     * Chinese model lands in [LocalVoiceModels].
     */
    val MANDARIN_ALIASES: Set<String> = setOf("zh", "cmn", "zh-cn", "zh-sg", "zh-tw", "zh-hans", "zh-hant")
    val CANTONESE_ALIASES: Set<String> = setOf("yue", "zh-hk", "zh-mo", "zh-hant-hk", "zh-hant-mo", "yue-hant")

    /** Primary language subtag of a BCP-47 tag, lowercased. */
    fun primarySubtag(tag: String): String = tag.trim().lowercase().substringBefore('-').substringBefore('_')

    /**
     * The local model family a tag resolves to, or null when no local model
     * covers it (the caller uses the system voice).
     *
     * Supertonic matches on the primary subtag; Chinese aliases resolve to
     * `"zh"` (Mandarin) or `"yue"` (Cantonese) so the Chinese model slot can
     * be filled in later without touching callers.
     */
    fun resolveLocalModel(tag: String): String? {
        val normalized = tag.trim().lowercase().replace('_', '-')
        if (normalized.isEmpty()) return null
        if (normalized in CANTONESE_ALIASES || normalized.startsWith("yue-")) return "yue"
        if (normalized in MANDARIN_ALIASES || normalized.startsWith("zh-") && !isHongKongOrMacau(normalized)) return "zh"
        // SenseVoice recognition tags without a region: plain primary subtag.
        val primary = primarySubtag(normalized)
        return if (primary in SUPERTONIC_LANGUAGES) primary else null
    }

    private fun isHongKongOrMacau(tag: String): Boolean =
        tag.endsWith("-hk") || tag.endsWith("-mo")
}
