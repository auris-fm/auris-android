package au.com.shiftyjelly.pocketcasts.preferences.voice

/**
 * The five steps of first-run setup, in the order the onboarding spec fixes them. Shared because
 * the stored resume point is the step's name: both the setup flow (account) and the gate's
 * `SetupAllowsListening` read it.
 */
enum class SetupStep {
    Headset,
    Microphone,
    WakeWord,
    Commands,
    Account,
    ;

    /** The one-based number the progress bar shows ("Step N of 5"). */
    val number: Int get() = ordinal + 1

    companion object {
        /** How many steps setup has; the progress bar fills one segment per step. */
        val count: Int get() = entries.size
    }
}
