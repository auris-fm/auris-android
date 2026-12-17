package au.com.shiftyjelly.pocketcasts.voicecontrol.mode

/**
 * Whether the next capture start is an AUTOMATIC RESUMPTION of listening the user already had
 * (`voice-intents.md:66/88`: the listening-start cue plays once, when a listening session THE
 * USER STARTED opens while a wake word is required; "never on automatic resume"). The gate, the
 * route and the engine can all put capture back on the air by themselves; none of those restarts
 * is the user's doing, so none of them cues.
 *
 * The service feeds ONE call per event, in the order it already processes them: a capture goes
 * live ([onCaptureLive]), a capture ends ([onCaptureEnded], with whether the user asked for it),
 * and the cue decision reads [suppressesCue] just before the next capture publishes. No route
 * or reason tracking: only who had the microphone last, and how it left them.
 *
 * Coverage: the sequences the review listed are unit-tested here. The service's calls are not
 * (no service-level test exists); the calls are one-per-event and ordered, so the class sees
 * exactly what the service saw.
 */
class CaptureResumption {

    // True when the last capture ended without the user asking — the next start is the
    // pipeline putting capture back, not the user opening it.
    private var lastEndWasAutomatic = false

    /** The capture is live: whatever ended the previous one is superseded. */
    fun onCaptureLive() {
        lastEndWasAutomatic = false
    }

    /** The capture ended; [userRequested] is whether the user asked for this stop. */
    fun onCaptureEnded(userRequested: Boolean) {
        lastEndWasAutomatic = !userRequested
    }

    /** The start now publishing follows an automatic end, so its cue is silent. */
    fun suppressesCue(): Boolean = lastEndWasAutomatic
}
