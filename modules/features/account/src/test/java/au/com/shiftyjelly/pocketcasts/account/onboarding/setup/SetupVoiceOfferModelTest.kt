package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The unsupported-language offer on step 1: shown only when the phone's language has no voice
 * support and no language was chosen before; choosing hides it and starts the download once.
 */
class SetupVoiceOfferModelTest {

    @Test
    fun `a phone whose language has voice support has no offer`() {
        assertFalse(SetupVoiceOfferModel(voiceSupported = true, chosenLanguage = null).showsOffer)
    }

    @Test
    fun `an unsupported phone with no choice yet is offered the supported languages`() {
        val offer = SetupVoiceOfferModel(voiceSupported = false, chosenLanguage = null)

        assertTrue(offer.showsOffer)
        assertEquals(8, offer.languages.size)
        assertTrue("en" in offer.languages)
    }

    @Test
    fun `a language already chosen before has no offer`() {
        assertFalse(SetupVoiceOfferModel(voiceSupported = false, chosenLanguage = "ja").showsOffer)
    }

    @Test
    fun `a blank choice is no choice, so the offer still shows`() {
        assertTrue(SetupVoiceOfferModel(voiceSupported = false, chosenLanguage = "").showsOffer)
    }

    @Test
    fun `choosing hides the offer and starts the download only once`() {
        val offer = SetupVoiceOfferModel(voiceSupported = false, chosenLanguage = null)

        assertTrue(offer.choose("ja"))
        assertFalse(offer.showsOffer)
        assertFalse("a second tap must not start the download again", offer.choose("fr"))
    }
}
