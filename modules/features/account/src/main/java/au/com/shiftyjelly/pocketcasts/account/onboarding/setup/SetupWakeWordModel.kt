package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

/**
 * Step 3 — the wake word. Setup sits listening, shows the wave while receiving input and
 * confirms "I heard you" when the bundled wake-word model detects the name; a miss keeps it
 * listening with a hint rather than moving on.
 */
class SetupWakeWordModel {

    var isListening: Boolean = true
        private set

    var didHearYou: Boolean = false
        private set

    var retryHintShown: Boolean = false
        private set

    /** The bundled model heard the name: confirm it and move on. */
    fun heardWakeWord(flow: SetupFlowModel) {
        didHearYou = true
        flow.advance()
    }

    /** The hint is guidance, not an ending: setup keeps listening. */
    fun showRetryHint() {
        retryHintShown = true
        isListening = true
    }
}
