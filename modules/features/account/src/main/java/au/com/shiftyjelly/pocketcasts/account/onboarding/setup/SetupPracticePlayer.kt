package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

/**
 * The player as step 4 needs it: play, pause, and a position it can move by a number of seconds.
 */
interface SetupPracticePlayer {
    val isCurrentlyPlaying: Boolean
    val currentPositionSeconds: Double

    /** True while a seek is still in flight, so a position read mid-seek is not a landed one. */
    val isSeeking: Boolean

    fun play()
    fun pause()
    fun skip(bySeconds: Int)

    /** Stops and unloads the clip; the step is over. */
    fun end()
}
