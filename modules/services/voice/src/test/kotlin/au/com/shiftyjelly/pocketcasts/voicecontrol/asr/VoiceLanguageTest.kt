package au.com.shiftyjelly.pocketcasts.voicecontrol.asr

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceLanguageTest {

    @Test
    fun `the language chosen in the intro offer wins over the phone locale`() {
        val voiceLanguage = VoiceLanguage(currentLocale = { Locale.ENGLISH }, languageOverride = { "de" })
        assertEquals("de", voiceLanguage.resolved())
    }

    @Test
    fun `without a chosen language the phone locale is used`() {
        val voiceLanguage = VoiceLanguage(currentLocale = { Locale.GERMAN }, languageOverride = { "" })
        assertEquals("de", voiceLanguage.resolved())
    }
}
