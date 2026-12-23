package au.com.shiftyjelly.pocketcasts.voicecontrol.speaker

import au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.SpeakerCheckReference.Decision
import au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.SpeakerCheckReference.Outcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * The same-speaker check during one grace period (recognition-pipeline spec,
 * "Same-speaker check during grace"): fed by ONE ordered event stream, drained by ONE
 * consumer, so every decision lands in submission order and the reference rules in
 * [SpeakerCheckReference] see the same order production produced.
 *
 * Submitters never touch the reference: an event is submitted synchronously into the
 * FIFO and the consumer applies it. Every follow-up event carries its own answer
 * deferred; the consumer answers EVERY follow-up exactly once, on every path, so the
 * engine can await a decision without a timeout — it awaits only after ASR, the
 * check's deadline, and an unanswered check (which the always-answering consumer
 * prevents) would read as [Decision.Error], which proceeds. Settling the queue
 * in tests reuses [submitFollowUp] with a too-short utterance read through the same
 * production accessor; there is no queue introspection.
 *
 * A dropped utterance (Different) is the ONLY outcome that does not reset the grace
 * timer; the engine reads [Outcome.resetsGraceTimer].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SpeakerCheckController {

    sealed interface Event {
        /** A wake-positive utterance: outside grace it opens the window; during grace it replaces the reference. */
        data class Wake(val speechSeconds: Float, val audio: FloatArray) : Event

        /** A wake-negative grace-period utterance: checked, or joined while the reference is pending. */
        data class FollowUp(
            val speechSeconds: Float,
            val audio: FloatArray,
            val answer: CompletableDeferred<Outcome>,
        ) : Event

        /** The grace window closed for any ordinary reason; the reference is dropped. */
        data object GraceEnded : Event

        /** Privacy closure always wins; the reference is dropped. */
        data object PrivacyClosure : Event
    }

    private val events = Channel<Event>(Channel.UNLIMITED)

    /** Captured at [start], never re-read: the consumer outlives any single caller's reference. */
    private var started = false

    /**
     * Starts the single consumer. Idempotent: the scope is captured here, not read per event.
     * The model's one-time load happens when the first window opens, never on a check.
     */
    fun start(scope: CoroutineScope) {
        if (started) return
        started = true
        scope.launch {
            for (event in events) apply(event)
        }
    }

    /** Submit in production order: call sites are synchronous, the consumer applies in FIFO order. */
    fun submitWake(speechSeconds: Float, audio: FloatArray) {
        events.trySend(Event.Wake(speechSeconds, audio))
    }

    /**
     * Submit one wake-negative grace utterance. Returns the deferred the engine awaits
     * (after ASR — the check's deadline).
     */
    fun submitFollowUp(speechSeconds: Float, audio: FloatArray): CompletableDeferred<Outcome> {
        val answer = CompletableDeferred<Outcome>()
        events.trySend(Event.FollowUp(speechSeconds, audio, answer))
        return answer
    }

    fun submitGraceEnded() {
        events.trySend(Event.GraceEnded)
    }

    fun submitPrivacyClosure() {
        events.trySend(Event.PrivacyClosure)
    }

    private fun apply(event: Event) {
        when (event) {
            is Event.Wake -> {
                // One-time model load at window open; the embedding pass on the opener's
                // audio happens in the same consumer turn.
                loadModel()
                reference.onOpener(
                    embedding = embedFn(event.audio),
                    speechSeconds = event.speechSeconds,
                    audio = event.audio,
                )
            }

            is Event.FollowUp -> {
                val outcome = applyFollowUp(event.speechSeconds, event.audio)
                // The answer is published FIRST: the engine reads the deferred at ASR
                // completion, and analytics must never delay (or race) that read.
                event.answer.complete(outcome)
                analytics(outcome.decision == Decision.Different)
            }

            Event.GraceEnded -> reference.onGraceEnded()
            Event.PrivacyClosure -> reference.onPrivacyClosure()
        }
    }

    private fun applyFollowUp(speechSeconds: Float, audio: FloatArray): Outcome {
        if (reference.isPending) {
            // Accepted WITHOUT a check; its audio joins the pending ones. When the joined
            // audio is ready, ONE embedding pass over ALL of it freezes the reference; the
            // completing utterance itself still proceeds unchecked (iOS contract: the NEXT
            // follow-up is the first checked one).
            reference.followUpAppendedWhilePending(speechSeconds, audio)
            if (reference.isReadyForJoinedEmbedding) {
                val joined = reference.joinedAudioForEmbedding()
                    ?: return Outcome(Decision.Error, proceeds = true, resetsGraceTimer = true, score = null)
                reference.freezeFromJoinedAudio(embedFn(joined))
            }
            return Outcome(Decision.Same, proceeds = true, resetsGraceTimer = true, score = null)
        }
        if (speechSeconds < SpeakerCheckReference.MIN_SPEECH_SECONDS) {
            return reference.check(score = null, speechSeconds = speechSeconds)
        }
        if (!reference.hasReference) {
            return Outcome(Decision.Error, proceeds = true, resetsGraceTimer = true, score = null)
        }
        val candidate = embedFn(audio) ?: return Outcome(Decision.Error, proceeds = true, resetsGraceTimer = true, score = null)
        val score = reference.scoreAgainst(candidate)
        return reference.check(score = score, speechSeconds = speechSeconds)
    }

    // ---- collaborators -------------------------------------------------------------------

    /** Injected by [configure] (engine DI): embeds samples on device; null without a model. */
    private lateinit var embedFn: (FloatArray) -> FloatArray?

    /** Injected: the model's one-time load; runs when the first window opens. */
    private lateinit var loadModel: () -> Unit

    /** Injected: one count per started check; true only on a Different decision. */
    private lateinit var analytics: (dropped: Boolean) -> Unit

    fun configure(embed: (FloatArray) -> FloatArray?, loadModel: () -> Unit, analytics: (dropped: Boolean) -> Unit) {
        this.embedFn = embed
        this.loadModel = loadModel
        this.analytics = analytics
    }

    private val reference = SpeakerCheckReference(threshold = DEFAULT_THRESHOLD)

    companion object {
        const val SAMPLE_RATE_HZ = 16_000

        /**
         * Placeholder until the threshold recording set exists (spec: at most 2 % of the
         * wearer's follow-ups dropped). The check is debug-only until then.
         */
        const val DEFAULT_THRESHOLD = 0.5f
    }
}
