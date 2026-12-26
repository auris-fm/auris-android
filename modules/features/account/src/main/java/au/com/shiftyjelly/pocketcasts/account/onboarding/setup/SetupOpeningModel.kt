package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import au.com.shiftyjelly.pocketcasts.preferences.Settings

/**
 * The opening's decision logic: whether the video (or, under reduce motion, the still lockup) has
 * to play. Owns the flow model it starts.
 */
class SetupOpeningModel(settings: Settings, private val reduceMotion: Boolean) {

    val flow: SetupFlowModel = SetupFlowModel(settings)

    /** With the system's reduce-motion setting on, the still mark, name and slogan show instead of the video. */
    val shouldPlayVideo: Boolean get() = flow.shouldPlayOpening && !reduceMotion

    /** Whether the opening is still to be shown at all (the clip plays once per install). */
    val shouldShowOpening: Boolean get() = flow.shouldPlayOpening
}
