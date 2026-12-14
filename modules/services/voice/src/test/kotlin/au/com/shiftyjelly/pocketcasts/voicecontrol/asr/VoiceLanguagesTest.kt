package au.com.shiftyjelly.pocketcasts.voicecontrol.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import au.com.shiftyjelly.pocketcasts.preferences.voice.VoiceLanguages
import java.util.Locale

/**
 * One source of truth for "this language has voice support". Both
 * [AsrBackendSelector] and the onboarding flow's step-3 skip must use it,
 * so the flow can never send a user into a language with no backend.
 */
class VoiceLanguagesTest {

    @Test
    fun `every language in the selector matrix is supported`() {
        for (lang in AsrBackendSelector.MATRIX_LANGUAGES) {
            assertTrue("selector language $lang must be supported", VoiceLanguages.supported(lang))
        }
    }

    @Test
    fun `the supported set is exactly the matrix`() {
        assertEquals(AsrBackendSelector.MATRIX_LANGUAGES, VoiceLanguages.SUPPORTED_LANGUAGES)
    }

    @Test
    fun `languages outside the matrix are unsupported`() {
        for (lang in listOf("it", "nl", "pt", "pl", "ru", "sv", "da", "cs", "tr", "ar", "hi", "th")) {
            assertFalse(lang, VoiceLanguages.supported(lang))
        }
        assertFalse(VoiceLanguages.supported(Locale.ITALY.language))
    }

    @Test
    fun `region variants resolve to their base language`() {
        assertFalse(VoiceLanguages.supported(Locale.Builder().setLanguage("pt").setRegion("BR").build().language))
        assertTrue(VoiceLanguages.supported(Locale.SIMPLIFIED_CHINESE.language))
    }
}
