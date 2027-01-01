package au.com.shiftyjelly.pocketcasts.voicecontrol.dialog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The app's live app-owned confirmation store (voice-intents.md > Multi-turn and Confirmation):
 * one record at a time, bound to its own pending id and read-back question.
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
    fun `an interrupted read-back cancels the pending confirmation whose question it is`() {
        val store = PendingConfirmationStore()
        val pending = store.beginFeedback()

        val cancelled = store.cancelIfQuestion(pending.question)

        assertNotNull("the read-back's own interruption cancels its confirmation", cancelled)
        assertNull("the pending flow is gone", store.current())
    }

    @Test
    fun `an interrupted line that is not the read-back leaves the pending confirmation alone`() {
        val store = PendingConfirmationStore()
        val pending = store.beginFeedback()

        val cancelled = store.cancelIfQuestion("Playing some episode")

        assertNull("another line's interruption does not cancel the confirmation", cancelled)
        assertEquals("the pending confirmation is still live", pending.pendingId, store.current()?.pendingId)
    }

    @Test
    fun `an old read-back's interruption cannot cancel a successor's confirmation`() {
        val store = PendingConfirmationStore()
        val first = store.beginFeedback(question = "I'll send this feedback: one. Send it?")
        val second = store.beginFeedback(question = "I'll send this feedback: two. Send it?")

        // The first read-back is interrupted after the second confirmation has begun.
        val cancelled = store.cancelIfQuestion(first.question)

        assertNull("a stale read-back's interruption cancels nothing", cancelled)
        assertEquals("the successor confirmation is intact", second.pendingId, store.current()?.pendingId)
    }
}
