package au.com.shiftyjelly.pocketcasts.voicecontrol.speaker

import au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.SpeakerCheckReference.Decision
import au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.SpeakerCheckReference.Outcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * The same-speaker check during one grace period (recognition-pipeline spec,
 * "Same-speaker check during grace"): fed by ONE ordered event stream, drained by ONE
 * consumer, so every decision lands in submission order and the reference rules in
 * [SpeakerCheckReference] see the same order production produced.
 *
 * Collaborators arrive on the constructor — there is no configure step — so an instance
 * built the way DI builds it has no unconfigured path: the first wake loads the model
 * and embeds (or embeds nothing, and every check reads Error and proceeds).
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
class SpeakerCheckController(
    /** Embeds samples on device; null without a model. */
    private val embed: (FloatArray) -> FloatArray?,
    /** The model's one-time load; runs when the first window opens. */
    private val loadModel: () -> Unit,
    /**
     * One count per checked follow-up, read at the engine's read site (the check's
     * deadline); true only when the read decision was Different. The controller
     * supplies the implementation; the engine decides WHEN the check is counted.
     */
    val onChecked: (dropped: Boolean) -> Unit,
) {

    sealed interface Event {
        /** A wake-positive utterance: outside grace it opens the window; during grace it replaces the reference. */
        data class Wake(val closeEpoch: Long, val speechSeconds: Float, val audio: FloatArray) : Event

        /** A wake-negative grace-period utterance: checked, or joined while the reference is pending. */
        data class FollowUp(
            val speechSeconds: Float,
            val audio: FloatArray,
            val handle: CheckHandle,
        ) : Event

        /**
         * The grace window closed (timeout or privacy close), stamped with the close's
         * epoch. The consumer drops the reference only when the epoch names a close at
         * or after the one the reference was created under; a stale close that arrives
         * after a newer reference cannot wipe it.
         */
        data class GraceEnded(val closeEpoch: Long) : Event
    }

    private val events = Channel<Event>(Channel.UNLIMITED)

    /** Idempotence flag for [start]: the consumer launches once, on the first window's scope. */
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

    /** Submit in production order: call sites are synchronous, the consumer applies in FIFO order.
     *  [closeEpoch] is the close count the signal reported at submission — the epoch the
     *  reference is created under. */
    fun submitWake(closeEpoch: Long, speechSeconds: Float, audio: FloatArray) {
        events.trySend(Event.Wake(closeEpoch, speechSeconds, audio))
    }

    /**
     * One submitted follow-up's handles. [started] completes as soon as the consumer
     * reaches this utterance's event and decides whether a check STARTED for it (speech
     * long enough against a frozen reference) — before any embedding runs, so the
     * engine can settle its count at the deadline without waiting for the check's
     * verdict. [answer] carries that verdict; the engine reads it only once completed.
     */
    class CheckHandle(
        val answer: CompletableDeferred<Outcome> = CompletableDeferred(),
        val started: CompletableDeferred<Boolean> = CompletableDeferred(),
    ) {
        /** An unstarted path: the engine's count settles on false, and the verdict follows. */
        internal fun settled(outcome: Outcome): Outcome {
            started.complete(false)
            return outcome
        }
    }

    /**
     * Submit one wake-negative grace utterance. Returns the handles the engine settles
     * the check with (after ASR — the check's deadline).
     */
    fun submitFollowUp(speechSeconds: Float, audio: FloatArray): CheckHandle {
        val handle = CheckHandle()
        events.trySend(Event.FollowUp(speechSeconds, audio, handle))
        return handle
    }

    fun submitGraceEnded(closeEpoch: Long) {
        events.trySend(Event.GraceEnded(closeEpoch))
    }

    /** The close epoch the reference was created under; a close at or after it drops the reference. */
    @Volatile private var referenceCloseEpoch = 0L

    private fun apply(event: Event) {
        when (event) {
            is Event.Wake -> {
                // One-time model load at window open; the embedding pass on the opener's
                // audio happens in the same consumer turn.
                loadModel()
                referenceCloseEpoch = event.closeEpoch
                reference.onOpener(
                    embedding = embed(event.audio),
                    speechSeconds = event.speechSeconds,
                    audio = event.audio,
                )
            }

            is Event.FollowUp -> {
                val outcome = applyFollowUp(event.handle, event.speechSeconds, event.audio)
                // The answer is published FIRST: the engine reads the deferred at ASR
                // completion, and nothing must delay (or race) that read.
                event.handle.answer.complete(outcome)
            }

            is Event.GraceEnded ->
                // A close AT OR AFTER the reference's epoch ends this reference: the drop
                // the close itself requires. A STALE close — delivered after a newer
                // reference was established — is ignored, so a late close can never wipe
                // the new window's reference.
                if (event.closeEpoch >= referenceCloseEpoch) reference.onGraceEnded()
        }
    }

    private fun applyFollowUp(handle: CheckHandle, speechSeconds: Float, audio: FloatArray): Outcome {
        if (reference.isPending) {
            // Accepted WITHOUT a check; its audio joins the pending ones. When the joined
            // speech holds 1.2 s, ONE embedding pass over ALL of it freezes the reference; the
            // completing utterance itself still proceeds unchecked (iOS contract: the NEXT
            // follow-up is the first checked one).
            reference.followUpAppendedWhilePending(speechSeconds, audio)
            if (reference.isReadyForJoinedEmbedding) {
                val joined = reference.joinedAudioForEmbedding()
                    ?: return Outcome(Decision.Error, proceeds = true, resetsGraceTimer = true, score = null)
                reference.freezeFromJoinedAudio(embed(joined))
            }
            return handle.settled(Outcome(Decision.Same, proceeds = true, resetsGraceTimer = true, score = null))
        }
        if (speechSeconds < SpeakerCheckReference.MIN_SPEECH_SECONDS) {
            return handle.settled(reference.check(score = null, speechSeconds = speechSeconds))
        }
        if (!reference.hasReference) {
            return handle.settled(Outcome(Decision.Error, proceeds = true, resetsGraceTimer = true, score = null))
        }
        // A check STARTS here: the engine's count settles on this signal, before the
        // embedding — the verdict itself may still be pending at the deadline.
        handle.started.complete(true)
        val candidate = embed(audio) ?: return Outcome(Decision.Error, proceeds = true, resetsGraceTimer = true, score = null)
        val score = reference.scoreAgainst(candidate)
        return reference.check(score = score, speechSeconds = speechSeconds).copy(counts = true)
    }

    private val reference = SpeakerCheckReference(threshold = DEFAULT_THRESHOLD)

    companion object {
        /**
         * Placeholder until the threshold recording set exists (spec: at most 2 % of the
         * wearer's follow-ups dropped). The check is debug-only until then.
         */
        const val DEFAULT_THRESHOLD = 0.5f
    }
}
