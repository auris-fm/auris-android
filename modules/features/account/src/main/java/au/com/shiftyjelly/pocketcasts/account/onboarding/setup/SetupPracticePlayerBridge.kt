package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupPracticeCommand
import kotlin.math.roundToInt

/**
 * Connects step 4's practice to the player.
 *
 * A command is only confirmed once the player reports the state that command was supposed to
 * produce, and only for the command on screen: a pause the person did not ask for (headset out,
 * an interruption) confirms nothing. The skip is confirmed when the seek completes and the
 * position has moved by the amount asked for — thirty seconds, never clamped to the clip's
 * remaining length — so ordinary playback drifting past a stale baseline can never pass for a
 * jump, and a clip too short for the jump cannot pass for one either.
 */
class SetupPracticePlayerBridge(
    private val player: SetupPracticePlayer,
    private val skipToleranceSeconds: Int = 1,
) {

    /**
     * Where the position stood when the skip was asked for. The skip is judged once, on the first
     * look at the player after its seek has finished, and the baseline is dropped either way.
     */
    private var skipBaseline: Double? = null

    /** The clip starting: practice needs it playing for "Auris, pause" to have something to stop. */
    fun started() {
        player.play()
    }

    /** The practice is over or the person left the step: stop the clip. */
    fun stopped() {
        player.pause()
    }

    /** Whether practice is waiting for this command: only the command on screen is taken. */
    fun accepts(command: SetupPracticeCommand, model: SetupPracticeModel): Boolean = model.currentCommand == command

    /**
     * A command reached practice through the voice pipeline, taken only when it is the command on
     * screen. Returns whether practice took it.
     */
    fun voiceCommand(command: SetupPracticeCommand, model: SetupPracticeModel): Boolean {
        if (!accepts(command, model)) return false
        model.record(command)
        when (command) {
            SetupPracticeCommand.Pause -> player.pause()

            SetupPracticeCommand.Play -> player.play()

            SetupPracticeCommand.SkipAhead -> {
                skipBaseline = player.currentPositionSeconds
                player.skip(bySeconds = command.skipSeconds ?: SetupPracticeCommand.SKIP_SECONDS)
            }

            else -> return false
        }
        return true
    }

    /** The player reported a change: read the real state and let the model decide. */
    fun playerStateChanged(model: SetupPracticeModel) {
        // Only the command the person actually said can be confirmed; a state the player reached
        // on its own (headset out, an interruption) is not the command.
        val commanded = model.commanded ?: return
        if (commanded != model.currentCommand) return
        when (commanded) {
            SetupPracticeCommand.Pause -> if (!player.isCurrentlyPlaying) model.playerDidPause()

            SetupPracticeCommand.Play -> if (player.isCurrentlyPlaying) model.playerDidPlay()

            SetupPracticeCommand.SkipAhead -> {
                // A position read mid-seek is the seek's target, not where the player landed.
                val baseline = skipBaseline ?: return
                if (player.isSeeking) return
                skipBaseline = null
                val moved = player.currentPositionSeconds - baseline
                model.playerDidSkip(bySeconds = moved.roundToInt())
            }

            else -> Unit
        }
    }
}
