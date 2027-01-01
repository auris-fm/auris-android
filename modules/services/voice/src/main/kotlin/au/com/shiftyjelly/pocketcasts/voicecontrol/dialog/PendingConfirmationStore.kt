package au.com.shiftyjelly.pocketcasts.voicecontrol.dialog

import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One app-owned confirmation the app is holding: the exact operation the cloud proposed, the
 * message it asks the listener to confirm, and the read-back line it spoke.
 *
 * The record IS the binding the spec requires ("Confirmation binds the exact target, arguments,
 * operation and current pending state"): an execution goes through this record's own operation and
 * arguments, never through a re-derived or re-arrived value, and a resolution is accepted only
 * against this record's [pendingId].
 */
data class PendingConfirmation(
    /** Minted when the confirmation BEGINS, carried on every cloud turn while it is pending. */
    val pendingId: String,
    /** `{tool, action}` of the operation the app will execute on confirm — e.g. `feedback.send`. */
    val tool: String,
    val action: String,
    /** The operation's EXACT arguments, as the cloud sent them (for `feedback.send`: `{message}`). */
    val arguments: Map<String, Any?>,
    /** The app's own confirmation question (what it spoke), carried as `pending_confirmation.question`. */
    val question: String,
    /** The language the read-back was spoken in, so the result line speaks the same one. */
    val languageTag: String,
    /**
     * What the turn that began this confirmation carried: the ASR language and the utterance, so
     * the read-back was resolved for it. Kept for the result line's language only.
     */
    val sourceLanguage: String? = null,
)

/**
 * The app's live app-owned confirmation (voice-intents.md > Multi-Turn and Confirmation;
 * cloud-assistant.md > Confirmation and clarification ownership).
 *
 * ONE pending confirmation at a time, owned by the app: begun when a cloud `action` names an
 * operation that requires confirmation (the app does not execute it), carried on every cloud turn
 * while it lives, and ended by exactly one settlement — a matching `pending_resolution`
 * (`confirm`, `deny`, `cancel`, `new_command`), a turn that carried it and ended without a
 * matching resolution, a preempting local control, or interruption. Every other path CLEARS it
 * without executing, so nothing can later execute from a stale reply.
 *
 * Thread-safe by atomic reference swap: the sink writes it from the turn coroutine and the
 * router reads it from the recognition path.
 */
@Singleton
class PendingConfirmationStore @Inject constructor() {

    private val pending = AtomicReference<PendingConfirmation?>(null)

    /** The live pending confirmation, or null. */
    fun current(): PendingConfirmation? = pending.get()

    /**
     * Begins a pending confirmation for [tool]/[action] with the cloud's exact [arguments] and the
     * app's read-back [question]. A previous pending confirmation, if any, is replaced — the newer
     * proposal is the one the listener is being asked about now.
     */
    fun begin(
        tool: String,
        action: String,
        arguments: Map<String, Any?>,
        question: String,
        languageTag: String,
        sourceLanguage: String? = null,
    ): PendingConfirmation {
        val record = PendingConfirmation(
            pendingId = UUID.randomUUID().toString(),
            tool = tool,
            action = action,
            arguments = arguments,
            question = question,
            languageTag = languageTag,
            sourceLanguage = sourceLanguage,
        )
        pending.set(record)
        return record
    }

    /**
     * Takes the pending confirmation IF [pendingId] matches the live record, atomically: a
     * resolution for a different (stale, superseded) record takes nothing and leaves the live one
     * alone. The caller decides what the outcome means; `confirm` is the only outcome that executes.
     */
    fun takeMatching(pendingId: String): PendingConfirmation? {
        while (true) {
            val live = pending.get() ?: return null
            if (live.pendingId != pendingId) return null
            if (pending.compareAndSet(live, null)) return live
        }
    }

    /** Cancels the live pending confirmation, if any. Returns the cancelled record. */
    fun cancel(): PendingConfirmation? = pending.getAndSet(null)

    /**
     * Cancels the live pending confirmation IF its own read-back [question] is the line that was
     * interrupted — a read-back that did not finish playing cancels the pending flow
     * (voice-intents.md > feedback: "If the read-back is interrupted ... the pending send is
     * cancelled and nothing is sent"). Matching on the question means an interruption of some
     * OTHER spoken line never cancels the confirmation. A successor reading back the same text
     * (the same message proposed twice) matches too — the listener heard it cut off.
     */
    fun cancelIfQuestion(question: String): PendingConfirmation? {
        while (true) {
            val live = pending.get() ?: return null
            if (live.question != question) return null
            if (pending.compareAndSet(live, null)) return live
        }
    }

    /**
     * Cancels only [pendingId]'s record if it is still the live one — a settlement for an older
     * record must not cancel a successor's confirmation.
     */
    fun cancelIfMatching(pendingId: String): PendingConfirmation? {
        while (true) {
            val live = pending.get() ?: return null
            if (live.pendingId != pendingId) return null
            if (pending.compareAndSet(live, null)) return live
        }
    }

    /** Test seam: forgets any pending confirmation. */
    fun clear() {
        pending.set(null)
    }
}
