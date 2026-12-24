package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The guided first try's sheet listens for its three commands through the
 * normal voice pipeline (spec onboarding.md, guided first try): a line is
 * ticked only when a recognized voice command for it ran AND the player's
 * real state confirms it.
 *
 * The confirmation is a state READ, not a caught event: the intent executor
 * snapshots the player state before the command's sink call, and after the
 * call returns waits a bounded time until the player's CURRENT state matches
 * the command — so a state the player already applied inside the call counts,
 * and so do later emissions. Android posts playback state asynchronously, so
 * an event caught in a window would be a thread race; a read of what the
 * player actually shows is not. Only the executor's own command path waits,
 * so a tap, a disconnect or an audio-focus pause (no command ran) ticks
 * nothing.
 */
@Singleton
class GuidedTryObserver @Inject constructor() {

    // The confirmation waits bounded for the player's state; that wait runs
    // off the executor's path so a command's response is never held for it.
    // Tests point this at a scope on their own scheduler. (Dagger cannot take
    // a defaulted constructor parameter here, so the scope is settable.)
    internal var scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val flow = MutableSharedFlow<GuidedTryStateMachine.Command>(extraBufferCapacity = 8)

    /** Hot stream of confirmed commands, in the order they confirmed. */
    val events: SharedFlow<GuidedTryStateMachine.Command> = flow

    /** Confirms [command] only when the player's post-command state satisfies
     *  it: the pre-call snapshot [first] gates the wait (the transition's
     *  starting point, and the skip line's origin), then [emissions] — which
     *  replays the player's current value — is read, bounded by [timeoutMs].
     *  Returns without emitting when no confirming state arrives in time —
     *  e.g. a pause on an already-paused player, where no transition exists.
     *  The sheet's reducer enforces the line order. */
    suspend fun confirm(
        command: GuidedTryStateMachine.Command,
        first: PlaybackState,
        emissions: Flow<PlaybackState>,
        timeoutMs: Long = CONFIRM_TIMEOUT_MS,
    ): Boolean {
        // A pause (play) line confirms only a playing->paused (paused->playing)
        // TRANSITION: a pause on an already-paused player (e.g. the voice
        // turn's own hold) never transitioned, so nothing the listener said
        // happened and the line stays unticked. The skip line only measures
        // the movement itself.
        val precondition = when (command) {
            // The voice turn's own HOLD may already have paused the player when
            // the wearer says "Auris, pause": the snapshot then reads paused
            // with the hold's own mark, and the line confirms from the current
            // state (paused after the command) without needing a transition.
            // A plain already-paused player has no hold mark and no transition:
            // nothing the wearer said happened, and the line stays unticked.
            GuidedTryStateMachine.Command.Pause -> first.isPlaying || first.changedByVoiceHold

            GuidedTryStateMachine.Command.Play -> !first.isPlaying

            GuidedTryStateMachine.Command.SkipAhead -> true
        }
        if (!precondition) return false
        val isMet = when (command) {
            GuidedTryStateMachine.Command.Pause -> { state: PlaybackState -> !state.isPlaying }

            GuidedTryStateMachine.Command.Play -> { state: PlaybackState -> state.isPlaying }

            // The line says "skip ahead 30 seconds": the position must actually
            // have moved by about that much from the pre-call snapshot, not
            // merely by any amount. The player's own rounding across the jump
            // is tolerated.
            GuidedTryStateMachine.Command.SkipAhead -> { state: PlaybackState ->
                state.positionMs - first.positionMs >= 25_000
            }
        }
        val confirmed = withTimeoutOrNull(timeoutMs) {
            // The state stream replays the player's current value on subscribe
            // (a behavior relay), so the read is always of the real
            // post-command state — including a held player that stayed paused.
            emissions.first { isMet(it) }
            true
        } ?: false
        if (confirmed) flow.emit(command)
        return confirmed
    }

    /** Fire-and-forget form: the intent executor confirms after a command's
     *  sink call without holding the response for the wait. */
    fun confirmAsync(
        command: GuidedTryStateMachine.Command,
        first: PlaybackState,
        emissions: Flow<PlaybackState>,
    ) {
        scope.launch { confirm(command, first, emissions) }
    }

    companion object {
        /** Android applies playback state asynchronously; two seconds bounds
         *  the wait without making the listener wait on a hung sink. */
        const val CONFIRM_TIMEOUT_MS = 2_000L
    }
}
