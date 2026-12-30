package au.com.shiftyjelly.pocketcasts.voicecontrol.feedback

internal object SpokenLine {
    /**
     * Resolves a spoken line AND the language tag its voice must use, for the UTTERANCE's
     * language, not the app UI locale: the user hears the refusal in the language they spoke.
     * Falls back to the default (English) line with "en" when the language is unknown or this
     * build has no translation for it.
     */
    fun forKey(key: String, resolver: SpokenTemplateResolver, language: String?): ResolvedSpokenLine {
        return resolver.resolveLocalized(key, language)
    }
}
