package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import au.com.shiftyjelly.pocketcasts.preferences.voice.VoiceLanguages

/**
 * The unsupported-language offer on step 1. A phone whose own language has no voice support is
 * told so in one line and offered the eight supported languages instead of the headset check;
 * choosing one writes the choice and starts that language's download once, and the offer hides
 * so step 1 shows the headset check.
 */
class SetupVoiceOfferModel(
    voiceSupported: Boolean,
    chosenLanguage: String?,
) {

    var showsOffer: Boolean = !voiceSupported && chosenLanguage.isNullOrBlank()
        private set

    /** The languages this phone can run voice in, in display order. */
    val languages: List<String> = VoiceLanguages.SUPPORTED_LANGUAGES.sorted()

    private var downloadStarted = false

    /** True when this tap should write the choice and start the download; only the first one does. */
    fun choose(language: String): Boolean {
        if (downloadStarted || !showsOffer) return false
        downloadStarted = true
        showsOffer = false
        return true
    }
}
