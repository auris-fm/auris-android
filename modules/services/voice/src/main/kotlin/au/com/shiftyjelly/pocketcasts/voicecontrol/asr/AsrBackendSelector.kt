package au.com.shiftyjelly.pocketcasts.voicecontrol.asr

import au.com.shiftyjelly.pocketcasts.preferences.voice.VoiceLanguages
import dagger.Lazy
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AsrBackendSelector @Inject constructor(
    private val senseVoiceBackend: Lazy<SenseVoiceBackend>,
    private val canaryFlashBackend: Lazy<CanaryFlashBackend>,
    /** The language the user chose in the intro's offer, or the OS locale when none was chosen. */
    private val voiceLanguage: VoiceLanguage,
) {

    /**
     * Manual override: force a product backend. Set to "sensevoice" or "canary-flash";
     * any other value is rejected.
     */
    var manualOverride: String? = null

    /**
     * Selects the ASR backend for the voice language ([VoiceLanguage.resolved]), or `null`
     * when that language is outside the product language set (unsupported; there is no
     * fallback).
     */
    fun select(): AsrBackend? {
        val override = manualOverride
        if (override != null) {
            return selectByOverride(override)
        }
        return selectByMatrix()
    }

    private fun selectByOverride(override: String): AsrBackend? {
        return when (override.lowercase()) {
            "sensevoice" -> senseVoiceBackend.get()
            "canary-flash" -> canaryFlashBackend.get()
            else -> error("Unknown backend override: $override")
        }
    }

    private fun selectByMatrix(): AsrBackend? {
        // Product matrix (by voice language):
        // 1. zh/ja/ko/yue -> SenseVoiceBackend (native text -> ML Kit translation)
        // 2. de/es/fr      -> CanaryFlashBackend (native translate to English)
        // 3. en            -> SenseVoiceBackend (fast non-autoregressive path; no translation)
        // 4. otherwise     -> unsupported (null)
        val language = voiceLanguage.resolved()
        return when {
            language in VoiceLanguages.SUPPORTED_LANGUAGES -> {
                when (language) {
                    in CANARY_FLASH_LANGS -> canaryFlashBackend.get()
                    else -> senseVoiceBackend.get()
                }
            }

            else -> null
        }
    }

    /** The language the backend is selected for: the chosen voice language, or the phone's locale. */
    fun resolvedLanguage(): String = voiceLanguage.resolved()

    companion object {
        /** The languages the selector's matrix answers for; kept in sync with [VoiceLanguages]. */
        val MATRIX_LANGUAGES: Set<String> = VoiceLanguages.SUPPORTED_LANGUAGES

        /** The languages routed to the canary-flash backend; everything else in the
         *  matrix goes to SenseVoice. Kept in sync with [VoiceLanguages]. */
        private val CANARY_FLASH_LANGS = setOf("de", "es", "fr")
    }
}
