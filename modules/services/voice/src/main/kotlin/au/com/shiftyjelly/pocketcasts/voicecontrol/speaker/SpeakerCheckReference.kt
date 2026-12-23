package au.com.shiftyjelly.pocketcasts.voicecontrol.speaker

import java.util.UUID

/**
 * The same-speaker check's reference for ONE grace period (recognition-pipeline spec,
 * "Same-speaker check during grace").
 *
 * A wake-positive utterance outside grace opens grace and is the opener: its embedding,
 * taken over the complete VAD segment, is the reference. When the opener has less than
 * 1.2 seconds of speech (a bare wake), the reference is PENDING: follow-ups are accepted
 * without a check and each one's AUDIO is appended, until the joined audio holds 1.2
 * seconds of speech — then ONE embedding over that joined audio freezes the reference
 * (more audio in one pass beats averaging short embeddings) and the joined audio is
 * released. From then on the reference is frozen: accepted follow-ups do not change it,
 * so a stranger who passes once does not pull it toward their voice. A wake-positive
 * utterance during grace replaces the reference under the same rules; a bare one makes
 * it pending again. The reference is dropped when grace ends for any reason and on
 * privacy closure; a new grace period never sees the previous reference.
 *
 * No embedding means no reference: an opener with enough speech but a failed embedding
 * leaves the reference EMPTY (every check answers [Decision.Error], which proceeds),
 * never frozen on an embedding that came from nothing.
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
        /**
         * True only when a check STARTED for this utterance: speech long enough, against a
         * frozen reference, run to a verdict (or abandoned at the deadline). The check's
         * count is one per started check — a pending join, a too-short utterance or a
         * no-reference error records nothing.
         */
        val counts: Boolean = false,
    )

    private sealed interface Contents {
        data class Pending(val audio: MutableList<FloatArray>, var speechSeconds: Float) : Contents
        data class Frozen(val embedding: FloatArray) : Contents
        data object Empty : Contents
    }

    private var contents: Contents = Contents.Empty

    /** True when the check can run: one embedding stands for this grace period. */
    val hasReference: Boolean get() = contents is Contents.Frozen

    val isPending: Boolean get() = contents is Contents.Pending

    /**
     * A wake-positive utterance (outside grace it opens grace; during grace it replaces the
     * reference under the same rules). Enough speech freezes its embedding as the reference;
     * a shorter one starts pending. A null embedding is not a reference: with enough speech
     * the reference stays empty (checks answer [Decision.Error] and proceed), with too little
     * speech it starts pending on the audio alone.
     */
    fun onOpener(embedding: FloatArray?, speechSeconds: Float, audio: FloatArray) {
        contents = when {
            speechSeconds >= MIN_SPEECH_SECONDS && embedding != null -> Contents.Frozen(embedding.copyOf())
            speechSeconds >= MIN_SPEECH_SECONDS -> Contents.Empty
            else -> Contents.Pending(mutableListOf(audio.copyOf()), speechSeconds)
        }
    }

    /**
     * A follow-up arrived while the reference is pending: it is accepted WITHOUT a check,
     * and its audio and speech time join the pending ones.
     */
    fun followUpAppendedWhilePending(speechSeconds: Float, audio: FloatArray) {
        val pending = contents as? Contents.Pending ?: return
        pending.audio.add(audio.copyOf())
        pending.speechSeconds += speechSeconds
    }

    /** The speech time held for the pending reference (opener plus every appended follow-up). */
    val joinedSpeechSeconds: Float?
        get() = (contents as? Contents.Pending)?.speechSeconds

    /** True when the joined pending audio holds enough speech to embed. */
    val isReadyForJoinedEmbedding: Boolean
        get() = (joinedSpeechSeconds ?: 0f) >= MIN_SPEECH_SECONDS

    /** The joined pending audio, for ONE embedding pass over all of it; null when not ready. */
    fun joinedAudioForEmbedding(): FloatArray? {
        val pending = contents as? Contents.Pending ?: return null
        if (!isReadyForJoinedEmbedding) return null
        val joined = FloatArray(pending.audio.sumOf { it.size })
        var at = 0
        for (chunk in pending.audio) {
            chunk.copyInto(joined, at)
            at += chunk.size
        }
        return joined
    }

    /**
     * Freeze the reference from the joined audio's embedding, releasing the audio: the
     * pending phase is over. A null embedding (the pass failed) leaves the reference
     * EMPTY — unusable, every check answers [Decision.Error] — rather than frozen on
     * an embedding that came from nothing.
     */
    fun freezeFromJoinedAudio(embedding: FloatArray?) {
        contents = if (embedding != null) Contents.Frozen(embedding.copyOf()) else Contents.Empty
    }

    /**
     * The check for one wake-negative grace-period follow-up. The score is null on a
     * check error, a missed deadline or a failed model load — the utterance proceeds as
     * if the check did not exist.
     */
    fun check(score: Float?, speechSeconds: Float): Outcome {
        // While the reference is pending, follow-ups are accepted without a check — the
        // accumulation rule judges the pending audio, not this utterance's score.
        if (contents is Contents.Pending) {
            return Outcome(Decision.Same, proceeds = true, resetsGraceTimer = true, score = null)
        }
        if (speechSeconds < MIN_SPEECH_SECONDS) {
            return Outcome(Decision.TooShort, proceeds = true, resetsGraceTimer = true, score = null)
        }
        if (contents !is Contents.Frozen || score == null) {
            return Outcome(Decision.Error, proceeds = true, resetsGraceTimer = true, score = null)
        }
        return if (score >= threshold) {
            Outcome(Decision.Same, proceeds = true, resetsGraceTimer = true, score = score)
        } else {
            // Different speaker: dropped silently, before routing. It does not reset the
            // grace timer; the timer runs from its last reset before this utterance, and
            // grace ends at once if that deadline passed while the utterance was spoken.
            Outcome(Decision.Different, proceeds = false, resetsGraceTimer = false, score = score)
        }
    }

    /**
     * The score of [candidate] against the frozen reference, or null when no reference is
     * set (pending, empty, or dropped). A dimension mismatch is a broken model, not a low
     * score, so it is null too. The reference embedding never leaves this class.
     */
    fun scoreAgainst(candidate: FloatArray): Float? {
        val frozen = contents as? Contents.Frozen ?: return null
        if (frozen.embedding.size != candidate.size) return null
        return SpeakerVoiceMatch.cosine(frozen.embedding, candidate)
    }

    /** The reference is dropped when grace ends for any reason. */
    fun onGraceEnded() {
        drop()
    }


    private fun drop() {
        // Overwrite before release, so no stale floats linger in a reused buffer.
        when (val c = contents) {
            is Contents.Frozen -> c.embedding.fill(0f)
            is Contents.Pending -> c.audio.forEach { it.fill(0f) }
            Contents.Empty -> Unit
        }
        contents = Contents.Empty
    }

    companion object {
        /** At 1 second, too many strangers pass to make the check worth its errors. */
        const val MIN_SPEECH_SECONDS = 1.2f
    }
}
