package au.com.shiftyjelly.pocketcasts.voicecontrol.intent

import au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.EarconId

sealed interface VoiceResponse {
    data object Silent : VoiceResponse
    data class Earcon(val id: EarconId) : VoiceResponse

    /**
     * A spoken line and the language tag its TTS voice must match. The two travel together — a
     * response cannot name text in one language while its voice speaks another; every producer
     * states the language the line was resolved in.
     *
     * [redactText] marks a line whose TEXT must never reach the logs (voice-intents.md > feedback:
     * the user's own words are "never logged ... not the read-back line"): the debug description
     * keeps the length and digest but drops the text.
     */
    data class Spoken(val text: String, val language: String, val redactText: Boolean = false) : VoiceResponse

    /**
     * An earcon followed by a spoken line; the line carries its own language as in [Spoken].
     *
     * [pendingConfirmationId] names the pending confirmation this line is the read-back for
     * (voice-intents.md > feedback): if this render is interrupted, the owner cancels THAT record
     * and no other — a successor that happens to ask the same question is not cancelled by its
     * predecessor's interruption.
     */
    data class Combined(
        val earcon: EarconId,
        val spokenText: String,
        val language: String,
        val redactText: Boolean = false,
        val pendingConfirmationId: String? = null,
    ) : VoiceResponse
}
