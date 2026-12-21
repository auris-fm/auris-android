package au.com.shiftyjelly.pocketcasts.voicecontrol.speaker

import java.util.UUID

/**
 * The same-speaker check's reference for ONE grace period (recognition-pipeline spec,
 * "Same-speaker check during grace").
 *
 * A wake-positive utterance outside grace opens grace and is the opener: its embedding,
 * taken over the complete VAD segment, is the reference. When the opener has less than
 * 1.2 seconds of speech (a bare wake), the reference is PENDING: follow-ups are accepted
 * without a check and each one's audio is appended, until the joined audio holds 1.2
 * seconds of speech — then ONE embedding over that joined audio freezes the reference
 * (more audio in one pass beats averaging short embeddings). From then on the reference
 * is frozen: accepted follow-ups do not change it, so a stranger who passes once does
 * not pull it toward their voice. A wake-positive utterance during grace replaces the
 * reference under the same rules; a bare one makes it pending again. The reference is
 * dropped when grace ends for any reason and on privacy closure; a new grace period
 * never sees the previous reference.
 */
class SpeakerCheckReference(private val threshold: Float) {

    /** What the check decided about one follow-up. */
    enum class Decision {
        /** Score at or above the threshold: the utterance proceeds as any grace-period utterance. */
        Same,
        /** Score below the threshold: dropped silently, before routing; the timer keeps its last reset. */
        Different,
        /** Under 1.2 seconds of speech: not checked; proceeds. */
        TooShort,
        /** A check error, a missed deadline or a failed model load: proceeds as if the check did not exist. */
        Error,
    }

    /** One check result: what was decided, and what the pipeline must do with it. */
    data class Outcome(
        val decision: Decision,
        /** True when the utterance is routed as usual (Same, TooShort, Error). */
        val proceeds: Boolean,
        /** True only when this utterance's close may reset the grace timer (never a Different drop). */
        val resetsGraceTimer: Boolean,
        val score: Float?,
    )

    private enum class State { None, Pending, Frozen }

    private var state = State.None
    private var reference: FloatArray? = null

    /** Joined speech seconds accumulated while the reference is pending (opener + follow-ups). */
    private var pendingSpeechSeconds = 0f

    /** True when the check can run: one embedding stands for this grace period. */
    val hasReference: Boolean get() = state == State.Frozen

    /** The frozen reference, or null while none is set (pending or no opener yet). */
    val referenceEmbedding: FloatArray? get() = if (state == State.Frozen) reference else null

    /**
     * A wake-positive utterance (outside grace it opens grace; during grace it replaces the
     * reference under the same rules). An embedding of at least 1.2 s of speech freezes the
     * reference at once; a shorter one is pending.
     */
    fun onOpener(captureId: UUID, embedding: FloatArray?, speechSeconds: Float) {
        if (speechSeconds < MIN_SPEECH_SECONDS || embedding == null) {
            state = State.Pending
            reference = null
            pendingSpeechSeconds = speechSeconds
        } else {
            state = State.Frozen
            reference = embedding.copyOf()
            pendingSpeechSeconds = 0f
        }
    }

    /**
     * A follow-up's audio while the reference is pending: accepted without a check, its
     * audio appended. When the joined audio reaches 1.2 seconds of speech, [onJoined]
     * receives the frozen reference (the caller embeds the joined audio in one pass) and
     * the joined audio is released. Returns true when the reference froze on this call.
     */
    fun onFollowUpAudioWhilePending(
        captureId: UUID,
        embedding: FloatArray,
        speechSeconds: Float,
        onJoined: (FloatArray, FloatArray) -> Unit,
    ): Boolean {
        if (state != State.Pending) return false
        pendingSpeechSeconds += speechSeconds
        if (pendingSpeechSeconds < MIN_SPEECH_SECONDS) return false
        state = State.Frozen
        onJoined(FloatArray(0), embedding.copyOf())
        reference = embedding.copyOf()
        pendingSpeechSeconds = 0f
        return true
    }

    /**
     * The check for one wake-negative grace-period follow-up. The score is null on a
     * check error, a missed deadline or a failed model load — the utterance proceeds as
     * if the check did not exist.
     */
    fun check(captureId: UUID, score: Float?, speechSeconds: Float): Outcome {
        // While the reference is pending, follow-ups are accepted without a check, whatever
        // their length — the accumulation rule judges them, not the score.
        if (state == State.Pending) return Outcome(Decision.TooShort, proceeds = true, resetsGraceTimer = true, score = null)
        if (speechSeconds < MIN_SPEECH_SECONDS) return Outcome(Decision.TooShort, proceeds = true, resetsGraceTimer = true, score = null)
        if (state != State.Frozen || score == null) return Outcome(Decision.Error, proceeds = true, resetsGraceTimer = true, score = null)
        return if (score >= threshold) {
            Outcome(Decision.Same, proceeds = true, resetsGraceTimer = true, score = score)
        } else {
            // Different speaker: dropped silently, before routing. It does not reset the
            // grace timer; the timer runs from its last reset before this utterance, and
            // grace ends at once if that deadline passed while the utterance was spoken.
            Outcome(Decision.Different, proceeds = false, resetsGraceTimer = false, score = score)
        }
    }

    /** An accepted follow-up: recorded for diagnostics, never moves the frozen reference. */
    fun acceptCheckedFollowUp(captureId: UUID) {
        // The reference stays exactly as it is.
    }

    /** The reference is dropped when grace ends for any reason. */
    fun onGraceEnded() {
        drop()
    }

    /** Privacy closure always wins: the reference is overwritten and released. */
    fun onPrivacyClosure() {
        drop()
    }

    private fun drop() {
        // Overwrite before release, so no stale floats linger in a reused buffer.
        reference?.fill(0f)
        reference = null
        state = State.None
        pendingSpeechSeconds = 0f
    }

    companion object {
        /** At 1 second, too many strangers pass to make the check worth its errors. */
        const val MIN_SPEECH_SECONDS = 1.2f
    }
}
