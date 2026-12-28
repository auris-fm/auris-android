package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import org.junit.Assert.assertEquals
import org.junit.Test

/** The guided first try is offered at the next playback start, only over the
 *  player with a minute remaining, once ever (spec onboarding.md). */
class GuidedTryOfferTest {

    private fun allTrue() = mapOf(
        "modelsReady" to true,
        "introFinished" to true,
        "micGranted" to true,
        "externalMicConnected" to true,
        "playerOnScreen" to true,
        "minuteRemaining" to true,
        "offeredBefore" to false,
    )

    private fun decide(vararg overrides: Pair<String, Boolean>): GuidedTryOffer.Decision {
        val args = allTrue() + overrides.toMap()
        return GuidedTryOffer.decide(
            modelsReady = args.getValue("modelsReady"),
            introFinished = args.getValue("introFinished"),
            micGranted = args.getValue("micGranted"),
            externalMicConnected = args.getValue("externalMicConnected"),
            playerOnScreen = args.getValue("playerOnScreen"),
            minuteRemaining = args.getValue("minuteRemaining"),
            offeredBefore = args.getValue("offeredBefore"),
        )
    }

    @Test
    fun `all conditions met offers`() {
        assertEquals(GuidedTryOffer.Decision.Offer, decide())
    }

    @Test
    fun `every single unmet condition defers without spending`() {
        for ((name, _) in allTrue().filterKeys { it != "offeredBefore" }) {
            assertEquals("flipping $name must defer", GuidedTryOffer.Decision.NotNow, decide(name to false))
        }
        assertEquals("offered before", GuidedTryOffer.Decision.NotNow, decide("offeredBefore" to true))
    }

    @Test
    fun `an offer decision is the one that marks offered`() {
        assertEquals(true, GuidedTryOffer.markedOffered(GuidedTryOffer.Decision.Offer))
        assertEquals(false, GuidedTryOffer.markedOffered(GuidedTryOffer.Decision.NotNow))
    }
}
