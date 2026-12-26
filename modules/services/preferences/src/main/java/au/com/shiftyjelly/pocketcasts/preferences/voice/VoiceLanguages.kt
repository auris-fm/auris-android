package au.com.shiftyjelly.pocketcasts.preferences.voice

/**
 * The product's voice-supported languages and the single check for
 * "does this language have voice support". Every consumer that gates
 * voice availability on language — the ASR backend selector and the
 * onboarding flow's microphone-step skip — must ask here, so the
 * answers can never disagree.
 */
object VoiceLanguages {
    val SUPPORTED_LANGUAGES: Set<String> = setOf("zh", "ja", "ko", "yue", "de", "es", "fr", "en")

    /** True when the given base language (ISO 639-1) has voice support. */
    fun supported(language: String): Boolean = language in SUPPORTED_LANGUAGES
}
