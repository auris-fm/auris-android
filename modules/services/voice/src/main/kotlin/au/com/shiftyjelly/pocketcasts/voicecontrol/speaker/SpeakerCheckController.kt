package au.com.shiftyjelly.pocketcasts.voicecontrol.speaker

import au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.SpeakerCheckReference.Decision
import au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.SpeakerCheckReference.Outcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import timber.log.Timber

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
     * The check's counts. A check STARTS when the consumer reaches its checked branch
     * (long-enough speech against a frozen reference) — the controller counts it there,
     * before any embedding, so a check abandoned at the deadline still counts. The DROP
     * is the engine's read decision; the engine calls [analytics] for it.
     */
    val analytics: SpeakerCheckAnalytics,
) {

    sealed interface Event {
        /** A wake-positive utterance: outside grace it opens the window; during grace it replaces the reference. */
        data class Wake(val closeEpoch: Long, val speechSeconds: Float, val audio: FloatArray) : Event

        /** A wake-negative grace-period utterance: checked, or joined while the reference is pending. */
        data class FollowUp(
            val speechSeconds: Float,
            val audio: FloatArray,
            val answer: CompletableDeferred<Outcome>,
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
            for (event in events) {
                // APPLY IS TOTAL: no collaborator's throw may kill the consumer — a dead
                // consumer would leave every later follow-up unanswered, hanging its
                // transcription behind a dead queue. A throwing event's follow-up reads
                // as an error (which proceeds) and the queue keeps running.
                try {
                    apply(event)
                } catch (t: Throwable) {
                    if (event is Event.FollowUp) {
                        event.answer.complete(
                            Outcome(Decision.Error, proceeds = true, resetsGraceTimer = true, score = null),
                        )
                    }
                    timberW(t)
                }
            }
        }
    }

    private fun timberW(t: Throwable) {
        Timber.w(t, "[SpeakerCheck] apply failed; follow-up reads as error")
    }

    /** Submit in production order: call sites are synchronous, the consumer applies in FIFO order.
     *  [closeEpoch] is the close count the signal reported at submission — the epoch the
     *  reference is created under. */
    fun submitWake(closeEpoch: Long, speechSeconds: Float, audio: FloatArray) {
        events.trySend(Event.Wake(closeEpoch, speechSeconds, audio))
    }

    /**
     * Submit one wake-negative grace utterance. Returns the deferred the engine reads
     * at its gate (after ASR — the check's deadline), ONLY if the verdict is already in:
     * an unanswered check reads as an error and proceeds, and routing never waits on
     * the check queue.
     */
    fun submitFollowUp(speechSeconds: Float, audio: FloatArray): CompletableDeferred<Outcome> {
        val answer = CompletableDeferred<Outcome>()
        events.trySend(Event.FollowUp(speechSeconds, audio, answer))
        return answer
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
                val outcome = applyFollowUp(event.speechSeconds, event.audio)
                // The answer is published FIRST: the engine reads the deferred at ASR
                // completion, and nothing must delay (or race) that read.
                event.answer.complete(outcome)
            }

            is Event.GraceEnded ->
                // The drop must be STRICTLY AFTER this reference's own epoch. The close
                // that ended the previous window bumps the counter and THEN fires its
                // hook, so a wake processed in between is stamped with THAT close's
                // epoch — its late hook event is stale for the new reference, not the
                // drop it needs. The close that ends THIS reference's window is the
                // next epoch; anything at or below this reference's stamp is ignored.
                if (event.closeEpoch > referenceCloseEpoch) reference.onGraceEnded()
        }
    }

    private fun applyFollowUp(speechSeconds: Float, audio: FloatArray): Outcome {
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
            return Outcome(Decision.Same, proceeds = true, resetsGraceTimer = true, score = null)
        }
        if (speechSeconds < SpeakerCheckReference.MIN_SPEECH_SECONDS) {
            return reference.check(score = null, speechSeconds = speechSeconds)
        }
        if (!reference.hasReference) {
            return Outcome(Decision.Error, proceeds = true, resetsGraceTimer = true, score = null)
        }
        // A check STARTS here: counted now, before the embedding, so one abandoned at
        // the deadline (or unread) still counts — the count is per started check.
        analytics.checkStarted()
        val candidate = embed(audio) ?: return Outcome(Decision.Error, proceeds = true, resetsGraceTimer = true, score = null)
        val score = reference.scoreAgainst(candidate)
        return reference.check(score = score, speechSeconds = speechSeconds)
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
