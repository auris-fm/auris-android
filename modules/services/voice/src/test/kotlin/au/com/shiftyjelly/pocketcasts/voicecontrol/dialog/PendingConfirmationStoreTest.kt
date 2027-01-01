package au.com.shiftyjelly.pocketcasts.voicecontrol.dialog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The app's live app-owned confirmation store (voice-intents.md > Multi-turn and Confirmation):
 * one record at a time, bound to its own pending id and read-back question. An interrupted
 * read-back cancels the record it was the read-back FOR — never another record, even one asking
 * the same question.
 */
class PendingConfirmationStoreTest {

    private fun PendingConfirmationStore.beginFeedback(question: String = "I'll send this feedback: it stops. Send it?") = begin(
        tool = "feedback",
        action = "send",
        arguments = mapOf("message" to "it stops"),
        question = question,
        languageTag = "en",
    )

    @Test
    fun `an interrupted read-back cancels the pending confirmation it was the read-back for`() {
        val store = PendingConfirmationStore()
        val pending = store.beginFeedback()

        val cancelled = store.cancelIfMatching(pending.pendingId)

        assertNotNull("the read-back's own interruption cancels its confirmation", cancelled)
        assertNull("the pending flow is gone", store.current())
    }

    @Test
    fun `an old read-back's interruption cannot cancel a successor's confirmation`() {
        val store = PendingConfirmationStore()
        val first = store.beginFeedback(question = "I'll send this feedback: one. Send it?")
        val second = store.beginFeedback(question = "I'll send this feedback: two. Send it?")

        // The first read-back is interrupted after the second confirmation has begun.
        val cancelled = store.cancelIfMatching(first.pendingId)

        assertNull("a stale read-back's interruption cancels nothing", cancelled)
        assertEquals("the successor confirmation is intact", second.pendingId, store.current()?.pendingId)
    }

    @Test
    fun `a successor asking the same question survives its predecessor's interrupted read-back`() {
        // The same message proposed twice: the successor's read-back has the very same text. The
        // predecessor's interrupted read-back names the predecessor's pending_id, so the
        // successor stays live.
        val store = PendingConfirmationStore()
        val first = store.beginFeedback()
        val second = store.beginFeedback()

        val cancelled = store.cancelIfMatching(first.pendingId)

        assertNull("the predecessor's interruption cancels nothing live", cancelled)
        assertEquals("the successor confirmation is intact", second.pendingId, store.current()?.pendingId)
    }
}
