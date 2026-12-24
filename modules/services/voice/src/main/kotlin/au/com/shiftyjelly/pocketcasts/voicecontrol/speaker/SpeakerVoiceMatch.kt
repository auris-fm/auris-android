package au.com.shiftyjelly.pocketcasts.voicecontrol.speaker

import kotlin.math.sqrt

/**
 * The same-speaker score: the cosine similarity of two embeddings (recognition-pipeline
 * spec, "Same-speaker check during grace"). The reference lives only in memory for one
 * grace period; nothing the check computes reaches disk, logs or uploads.
 */
class SpeakerVoiceMatch(
    private val source: Source,
    /** The current reference embedding, or null while none is set (the score is then undefined). */
    private val reference: () -> FloatArray?,
) {

    /** Supplies embeddings on device: the model's own features, nothing stored. */
    fun interface Source {
        /** The embedding of [samples], or null when the model is unavailable or fails. */
        suspend fun embed(samples: FloatArray, sampleRateHz: Int): FloatArray?
    }

    /**
     * The follow-up's score against the reference, or null when either side cannot be
     * embedded (no reference yet, or the model failed): the caller treats null as an error
     * and lets the utterance proceed.
     */
    suspend fun score(samples: FloatArray, sampleRateHz: Int): Float? {
        val ref = reference() ?: return null
        val candidate = source.embed(samples, sampleRateHz) ?: return null
        // A dimension mismatch is not a low score but a broken model: no score, proceed.
        if (ref.size != candidate.size) return null
        return cosine(ref, candidate)
    }

    companion object {
        fun cosine(a: FloatArray, b: FloatArray): Float {
            var dot = 0.0
            var na = 0.0
            var nb = 0.0
            val n = minOf(a.size, b.size)
            for (i in 0 until n) {
                dot += a[i] * b[i]
                na += a[i] * a[i]
                nb += b[i] * b[i]
            }
            if (na == 0.0 || nb == 0.0) return 0f
            return (dot / (sqrt(na) * sqrt(nb))).toFloat()
        }
    }
}
