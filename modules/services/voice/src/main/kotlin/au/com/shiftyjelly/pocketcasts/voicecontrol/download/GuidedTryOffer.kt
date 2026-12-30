package au.com.shiftyjelly.pocketcasts.voicecontrol.download

/**
 * Onboarding, guided first try (spec onboarding.md): once setup ended without
 * command practice and voice can work — models (plus translation where the
 * language needs it) ready, microphone granted, an external microphone
 * connected — Auris offers one guided try at the NEXT PLAYBACK START: a small
 * sheet over the player with the three commands. The sheet is shown only
 * while the player is on screen and at least a minute remains; otherwise the
 * offer waits for the next qualifying start, spending nothing. It can be
 * dismissed and is offered once — spent on finishing and on dismissal alike.
 * Without the microphone it is not offered at all; turning voice on later in
 * Settings offers it at the next playback start.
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
        externalMicConnected: Boolean,
        playerOnScreen: Boolean,
        minuteRemaining: Boolean,
        offeredBefore: Boolean,
    ): Decision = if (modelsReady && introFinished && micGranted && externalMicConnected &&
        playerOnScreen && minuteRemaining && !offeredBefore
    ) {
        Decision.Offer
    } else {
        Decision.NotNow
    }

    /** Whether making this decision consumes the single offer. */
    fun markedOffered(decision: Decision): Boolean = decision == Decision.Offer
}
