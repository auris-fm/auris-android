package au.com.shiftyjelly.pocketcasts.voicecontrol.intent

import au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.EarconId

sealed interface VoiceResponse {
    data object Silent : VoiceResponse
    data class Earcon(val id: EarconId) : VoiceResponse

    /**
     * [language] is the language of [text] itself — the rendered template's
     * language (spec tts.md §Language Mapping), never the routing language.
     * English today; localized templates carry their own tag later.
     */
    data class Spoken(val text: String, val language: String = "en") : VoiceResponse
    data class Combined(val earcon: EarconId, val spokenText: String, val language: String = "en") : VoiceResponse
}
