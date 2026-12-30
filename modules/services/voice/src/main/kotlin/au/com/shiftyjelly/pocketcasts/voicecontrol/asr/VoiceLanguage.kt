package au.com.shiftyjelly.pocketcasts.voicecontrol.asr

import au.com.shiftyjelly.pocketcasts.voicecontrol.download.LanguageOverrideFn
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The language voice runs in: the language the user chose in the intro's offer when there is
 * one (ISO 639-1, empty when none was chosen), the phone's locale otherwise. The ASR backend
 * selection, Canary's source language and the translation model all ask here, so they can
 * never disagree about the language.
 */
@Singleton
class VoiceLanguage @Inject constructor(
    private val currentLocale: () -> Locale,
    @LanguageOverrideFn private val languageOverride: () -> String,
) {
    fun resolved(): String = languageOverride().takeIf { it.isNotBlank() } ?: currentLocale().language
}
