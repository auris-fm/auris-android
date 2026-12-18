package au.com.shiftyjelly.pocketcasts.voicecontrol.download

/**
 * Whether the models' finishing in the background should notify the guided
 * try's offer (spec onboarding.md, guided first try): the notification is
 * posted only when notification permission is already granted, the intro is
 * finished, the microphone is granted, and the offer has not been spent. This
 * flow adds no notification prompt of its own; without the permission the try
 * is offered the next time the app opens, and in the foreground the app offers
 * in place.
 */
object GuidedTryFinishNotification {
    fun shouldNotify(
        inForeground: Boolean,
        introFinished: Boolean,
        micGranted: Boolean,
        notificationPermission: Boolean,
        offeredBefore: Boolean,
        languageSupported: Boolean,
    ): Boolean =
        !inForeground &&
            introFinished &&
            micGranted &&
            notificationPermission &&
            !offeredBefore &&
            languageSupported
}
