package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * The guided first try's sheet listens for its three commands through the
 * normal voice pipeline (spec onboarding.md, guided first try): a line is
 * ticked only when a recognized voice command for it runs AND the player's
 * real state confirms it.
 *
 * The confirmation window is the command's sink call itself: the intent
 * executor [arms][arm] just before it applies the command and [disarms][disarm]
 * after the call returns. Only player state that arrives INSIDE that window
 * can confirm a line — learned from the iOS review: the player posts its
 * pause/seek state synchronously inside the call, so a post-call arm would
 * never see it, and a tap, a disconnect or an audio-focus pause (state
 * arriving outside the window) ticks nothing.
 */
@Singleton
class GuidedTryObserver @Inject constructor() {

    private val flow = MutableSharedFlow<GuidedTryStateMachine.Command>(extraBufferCapacity = 8)

    /** Hot stream of confirmed commands, in the order they confirmed. */
    val events: SharedFlow<GuidedTryStateMachine.Command> = flow

    @Volatile
    private var armed: GuidedTryStateMachine.Command? = null

    /** The player position last seen, updated by every forwarded state. */
    @Volatile
    private var lastPositionMs: Int = 0

    /** The position when the arm happened: the skip line measures its
     *  30-second jump from here. */
    @Volatile
    private var lastPositionMsBeforeArm: Int = 0

    /** The intent executor calls this just before the command's sink call. */
    fun arm(command: GuidedTryStateMachine.Command) {
        lastPositionMsBeforeArm = lastPositionMs
        armed = command
    }

    /** The intent executor calls this after the command's sink call returned;
     *  from here on, player state confirms nothing. */
    fun disarm() {
        armed = null
    }

    /** Player-state facts, forwarded live from the playback state stream. */
    fun onPlaybackState(isPlaying: Boolean, positionMs: Int) {
        lastPositionMs = positionMs
        val command = armed ?: return
        val confirmed = when (command) {
            GuidedTryStateMachine.Command.Pause -> !isPlaying

            GuidedTryStateMachine.Command.Play -> isPlaying

            // The line says "skip ahead 30 seconds": the position must actually
            // have moved by about that much, not merely by any amount. The
            // player's own rounding across the jump is tolerated.
            GuidedTryStateMachine.Command.SkipAhead -> positionMs - lastPositionMsBeforeArm >= 25_000
        }
        if (confirmed) {
            // One confirmation per window; the executor's disarm closes it too.
            armed = null
            flow.tryEmit(command)
        }
    }
}
