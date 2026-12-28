package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

/**
 * Step 3 — the wake word. Setup sits listening, shows the wave while receiving input and
 * confirms "I heard you" when the bundled wake-word model detects the name; a miss is 8 seconds
 * of active listening with no detection, after which the "move the mic closer" hint appears and
 * listening goes on.
 */
class SetupWakeWordModel {

    var isListening: Boolean = true
        private set

    var didHearYou: Boolean = false
        private set

    var retryHintShown: Boolean = false
        private set

    /**
     * The wave appears only once the name is heard (spec ruling): no wave while the step merely
     * listens, so it needs no new signal -- heard means wave.
     */
    val showsListeningWave: Boolean
        get() = didHearYou

    /** Active listening accrued so far; the caller only ticks it while capture is running. */
    private var activeListeningSeconds: Double = 0.0

    /**
     * The bundled model heard the name: confirm it and stay on the step. The way forward is the
     * screen's own "Continue" (onboarding.md step 3: after "I heard you", "Continue" goes to
     * step 4), so listening stops but the step does not move on its own.
     */
    fun heardWakeWord(flow: SetupFlowModel) {
        didHearYou = true
        isListening = false
    }

    /**
     * The screen's timer ticked: [elapsedSeconds] of active listening just passed with no
     * detection. Time the gate blocked or that was lost with the microphone never reaches here,
     * so only real listening counts.
     */
    fun tick(elapsedSeconds: Double) {
        if (!isListening || retryHintShown) return
        activeListeningSeconds += elapsedSeconds
        if (activeListeningSeconds >= MISS_AFTER_SECONDS) showRetryHint()
    }

    /**
     * The hint is guidance, not an ending: setup keeps listening. Once shown it stays, so a later
     * miss does not reset it.
     */
    fun showRetryHint() {
        retryHintShown = true
        isListening = true
    }

    companion object {
        /** onboarding.md, step 3: a miss is 8 seconds of active listening with no detection. */
        const val MISS_AFTER_SECONDS: Double = 8.0

        /** How often the step ticks the miss clock while it is up. */
        const val TICK_SECONDS: Double = 0.25
    }
}
