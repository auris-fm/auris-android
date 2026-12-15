package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Onboarding, guided first try: when the models are ready, the intro is
 * finished and the microphone is granted, Auris offers one guided try. It can
 * be dismissed and is offered once. Without the microphone it is never
 * offered; turning voice on later in Settings offers it then.
 */
class GuidedTryOfferTest {

    private fun offer(
        modelsReady: Boolean = true,
        introFinished: Boolean = true,
        micGranted: Boolean = true,
        offeredBefore: Boolean = false,
    ) = GuidedTryOffer.decide(
        modelsReady = modelsReady,
        introFinished = introFinished,
        micGranted = micGranted,
        offeredBefore = offeredBefore,
    )

    @Test
    fun `ready, intro finished and microphone granted offers the try`() {
        assertEquals(GuidedTryOffer.Decision.Offer, offer())
    }

    @Test
    fun `without the microphone it is not offered`() {
        assertEquals(GuidedTryOffer.Decision.NotNow, offer(micGranted = false))
    }

    @Test
    fun `before the intro is finished it is not offered outside step 7`() {
        assertEquals(GuidedTryOffer.Decision.NotNow, offer(introFinished = false))
    }

    @Test
    fun `before the models are ready it is not offered`() {
        assertEquals(GuidedTryOffer.Decision.NotNow, offer(modelsReady = false))
    }

    @Test
    fun `it is offered only once`() {
        assertEquals(GuidedTryOffer.Decision.NotNow, offer(offeredBefore = true))
    }

    @Test
    fun `offering marks it as offered`() {
        assertEquals(GuidedTryOffer.Decision.Offer, offer())
        assertEquals(true, GuidedTryOffer.markedOffered(GuidedTryOffer.Decision.Offer))
        assertEquals(false, GuidedTryOffer.markedOffered(GuidedTryOffer.Decision.NotNow))
    }
}
