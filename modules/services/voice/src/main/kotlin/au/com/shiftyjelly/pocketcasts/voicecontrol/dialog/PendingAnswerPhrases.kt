package au.com.shiftyjelly.pocketcasts.voicecontrol.dialog

/**
 * The pending answer phrases (voice-intents.md > Multi-turn and Confirmation): the utterances that
 * are an answer to a pending confirmation question, whatever language the user spoke.
 *
 * The check runs on the ENGLISH routing text (`routerTranscript`), so one list covers every
 * supported language. Both apps use the table unchanged; a phrase is added in the spec, never on
 * one platform. Normalise the utterance and each entry the same way (lowercase, trim, remove
 * punctuation), then require a WHOLE-utterance exact match.
 */
object PendingAnswerPhrases {

    /** Affirmation. */
    val AFFIRMATION = setOf("yes", "yeah", "yep", "sure", "ok", "okay", "confirm", "go ahead", "do it")

    /** Refusal. */
    val REFUSAL = setOf("no", "nope", "don't", "do not")

    /** Cancellation. */
    val CANCELLATION = setOf("cancel", "stop", "never mind", "forget it", "start over")

    private val ALL = AFFIRMATION + REFUSAL + CANCELLATION

    /** The table normalised the same way the utterance is, so `don't` matches `dont` and `don't.` alike. */
    private val NORMALIZED: Set<String> = ALL.map(::normalize).toSet()

    /**
     * Lowercase, trim, and remove punctuation — applied identically to the utterance and to every
     * table entry, so the comparison is a whole-utterance exact match on the normalised form.
     */
    fun normalize(text: String): String = text
        .lowercase()
        .replace(Regex("[\\p{P}\\p{S}]"), "")
        .replace(Regex("\\s+"), " ")
        .trim()

    /** True when the whole (normalised) utterance is one of the pending answer phrases. */
    fun isPendingAnswerPhrase(routerTranscript: String): Boolean = normalize(routerTranscript) in NORMALIZED
}
