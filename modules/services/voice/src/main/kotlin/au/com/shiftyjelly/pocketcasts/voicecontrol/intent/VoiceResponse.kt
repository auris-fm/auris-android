package au.com.shiftyjelly.pocketcasts.voicecontrol.intent

import au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.EarconId

sealed interface VoiceResponse {
    data object Silent : VoiceResponse
    data class Earcon(val id: EarconId) : VoiceResponse

    /**
     * A spoken line and the language tag its TTS voice must match. The two travel together — a
     * response cannot name text in one language while its voice speaks another; every producer
     * states the language the line was resolved in.
     */
    data class Spoken(val text: String, val language: String) : VoiceResponse

    /** An earcon followed by a spoken line; the line carries its own language as in [Spoken]. */
    data class Combined(val earcon: EarconId, val spokenText: String, val language: String) : VoiceResponse
}
