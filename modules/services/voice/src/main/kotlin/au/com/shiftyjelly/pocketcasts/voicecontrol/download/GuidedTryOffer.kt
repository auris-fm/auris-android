package au.com.shiftyjelly.pocketcasts.voicecontrol.download

/**
 * Onboarding, guided first try: when the models are ready, the intro is
 * finished and the microphone is granted, Auris offers one guided try
 * ("Put your earbuds in and say: Auris, pause"). It can be dismissed and is
 * offered once; without the microphone it is not offered at all — turning
 * voice on later in Settings offers it then.
 */
object GuidedTryOffer {

    enum class Decision {
        /** Show the guided try now, and record that it was offered. */
        Offer,

        /** The conditions are not met (yet); do not offer, and do not spend
         *  the one offer on it. */
        NotNow,
    }

    fun decide(
        modelsReady: Boolean,
        introFinished: Boolean,
        micGranted: Boolean,
        offeredBefore: Boolean,
    ): Decision =
        if (modelsReady && introFinished && micGranted && !offeredBefore) {
            Decision.Offer
        } else {
            Decision.NotNow
        }

    /** Whether making this decision consumes the single offer. */
    fun markedOffered(decision: Decision): Boolean = decision == Decision.Offer
}
