package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupPracticeCommand
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupPracticeHandoff
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * One run of step 4's practice: the clip, the player driving it, the commands it confirms, and
 * the voice commands it takes while the step is on screen.
 *
 * The session owns the handoff while it runs: the pipeline offers the three practice commands
 * here first, and the session takes only the command on screen.
 */
class SetupPracticeSession(
    private val player: SetupPracticePlayer,
    private val handoff: SetupPracticeHandoff,
    val model: SetupPracticeModel,
    private val onChanged: () -> Unit,
) {

    private val bridge = SetupPracticePlayerBridge(player)
    private var ticker: Job? = null

    /** The live line's clock: the clip's position, and whether it is playing. */
    val isPlaying: Boolean get() = player.isCurrentlyPlaying
    val positionSeconds: Double get() = player.currentPositionSeconds

    /**
     * The step is up: the handoff is installed and, with the models on disk, the clip starts
     * playing; the ticker reads the player back so a command is confirmed by its real state.
     */
    fun start(scope: CoroutineScope) {
        handoff.install { command ->
            val taken = bridge.voiceCommand(command, model)
            if (taken) onChanged()
            taken
        }
        if (model.downloadReady) bridge.started()
        ticker?.cancel()
        ticker = scope.launch {
            while (isActive) {
                bridge.playerStateChanged(model)
                onChanged()
                delay(TICK_MS)
            }
        }
        onChanged()
    }

    /** The download finished while the step is up: practice can begin. */
    fun downloadBecameReady() {
        if (model.downloadReady) return
        model.downloadBecameReady()
        bridge.started()
        onChanged()
    }

    fun updateDownload(percent: Int) {
        model.updateDownload(percent)
        onChanged()
    }

    /** The step went away or practice is over: the clip stops and the handoff is released. */
    fun stop() {
        ticker?.cancel()
        ticker = null
        handoff.clear()
        bridge.stopped()
        player.end()
    }

    companion object {
        private const val TICK_MS = 100L
    }
}
