package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState

/**
 * The in-app "Getting voice ready · N%" line (spec onboarding.md, model
 * download, progress): after the intro, a small line sits in the app until the
 * models are ready. While the intro runs, nothing about the download is shown;
 * a failure or the free-space refusal is owned by Settings → Voice Control,
 * which carries the retry, so the quiet line hides for those too.
 */
object GettingReadyLine {

    data class Ui(
        val visible: Boolean,
        val progressPercent: Int? = null,
    ) {
        companion object {
            val Hidden = Ui(visible = false)
        }
    }

    fun update(
        state: ModelDownloadState,
        onboardingDone: Boolean,
        languageSupported: Boolean,
    ): Ui = when {
        !onboardingDone || !languageSupported -> Ui.Hidden
        state is ModelDownloadState.Downloading -> Ui(visible = true, progressPercent = state.progressPercent)
        else -> Ui.Hidden
    }
}
