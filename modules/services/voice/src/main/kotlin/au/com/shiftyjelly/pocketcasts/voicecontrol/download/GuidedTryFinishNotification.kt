package au.com.shiftyjelly.pocketcasts.voicecontrol.download

/**
 * Whether the models' finishing in the background should notify that voice is
 * ready (spec onboarding.md, guided first try): the notification is posted
 * only when notification permission is already granted, the intro is
 * finished, the microphone is granted, and it has not been posted before. It
 * NEVER spends the guided-try offer — the sheet comes only at a playback
 * start over the player. Without the permission nothing posts, and the try is
 * offered in the app at the next qualifying start.
 */
object GuidedTryFinishNotification {
    fun shouldNotify(
        inForeground: Boolean,
        introFinished: Boolean,
        micGranted: Boolean,
        notificationPermission: Boolean,
        notifiedBefore: Boolean,
        languageSupported: Boolean,
    ): Boolean = !inForeground &&
        introFinished &&
        micGranted &&
        notificationPermission &&
        !notifiedBefore &&
        languageSupported
}
