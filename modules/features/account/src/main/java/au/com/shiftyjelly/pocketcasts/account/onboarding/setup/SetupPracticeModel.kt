package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupPracticeCommand

/**
 * Step 4 — practice on the bundled clip. A command is confirmed only by the player's real state,
 * so the model takes player events and decides what to show next. Until the models are on disk
 * the step shows their download and "Practice later" instead of the commands.
 */
class SetupPracticeModel(
    downloadReady: Boolean,
    private val skipToleranceSeconds: Int = 1,
) {

    var currentCommand: SetupPracticeCommand? = if (downloadReady) SetupPracticeCommand.Pause else null
        private set

    var downloadPercent: Int? = null
        private set

    /** The command the person actually said: only a commanded state confirms anything. */
    var commanded: SetupPracticeCommand? = null
        private set

    var downloadReady: Boolean = downloadReady
        private set

    /** The practice needs the downloaded recognition and router models; until then, its percent. */
    fun updateDownload(percent: Int) {
        if (downloadReady) return
        downloadPercent = percent
    }

    /** The download finished while the person was on the step: practice can begin. */
    fun downloadBecameReady() {
        if (downloadReady) return
        downloadReady = true
        downloadPercent = null
        currentCommand = SetupPracticeCommand.Pause
    }

    /** "Practice later" goes to the account step and leaves practice to the guided first try. */
    fun practiceLater(flow: SetupFlowModel) {
        if (downloadReady) return
        flow.jumpTo(au.com.shiftyjelly.pocketcasts.preferences.voice.SetupStep.Account)
    }

    /** The practice took a spoken command for the step on screen. */
    fun record(command: SetupPracticeCommand) {
        if (command != currentCommand) return
        commanded = command
    }

    fun playerDidPause() {
        if (currentCommand != SetupPracticeCommand.Pause) return
        currentCommand = SetupPracticeCommand.Play
    }

    fun playerDidPlay() {
        if (currentCommand != SetupPracticeCommand.Play) return
        currentCommand = SetupPracticeCommand.SkipAhead
    }

    /**
     * The seek landed [bySeconds] from where the skip was asked for. [expectedSeconds] is the move
     * the clip allowed — the seconds asked for, or less where the clip ended before the jump did.
     */
    fun playerDidSkip(bySeconds: Int, expectedSeconds: Int = SetupPracticeCommand.SKIP_SECONDS) {
        if (currentCommand != SetupPracticeCommand.SkipAhead) return
        if (expectedSeconds <= 0) return
        if (kotlin.math.abs(bySeconds - expectedSeconds) > skipToleranceSeconds) return
        currentCommand = SetupPracticeCommand.Done
    }

    /** All three commands done: practice is finished, so the guided first try need not offer it again. */
    fun finish(flow: SetupFlowModel, settings: Settings) {
        settings.onboardingGuidedFirstTryPractised.set(true, updateModifiedAt = false)
        flow.jumpTo(au.com.shiftyjelly.pocketcasts.preferences.voice.SetupStep.Account)
    }
}
