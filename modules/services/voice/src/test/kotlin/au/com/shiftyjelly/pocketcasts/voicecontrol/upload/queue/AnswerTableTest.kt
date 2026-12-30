package au.com.shiftyjelly.pocketcasts.voicecontrol.upload.queue

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnswerTableTest {
    @Test
    fun `an accepted recording is deleted`() {
        assertEquals(Answer.Accepted, AnswerTable.classify(201))
        assertEquals(Answer.Accepted, AnswerTable.classify(200))
    }

    @Test
    fun `401 refreshes sign-in rather than deleting`() {
        // 401 is a 4xx. If the 4xx rule were checked first this would delete the user's audio
        // every time their token expired.
        assertEquals(Answer.RefreshSignIn, AnswerTable.classify(401))
    }

    @Test
    fun `every other 4xx is a final refusal`() {
        for (status in listOf(400, 403, 404, 409, 410, 413, 415, 422, 429, 451, 499)) {
            assertEquals("status $status", Answer.Delete, AnswerTable.classify(status))
        }
    }

    @Test
    fun `410 enrollment retired deletes the recording and is never retried`() {
        // The Voice Sharing answers table (`410 enrollment_retired`): the
        // account's enrollment is gone, so this recording is deleted and never sent again — which
        // is the same decision as every other final refusal. Pinned by name so a future reordering
        // of the 4xx rule cannot start retrying it.
        assertEquals(Answer.Delete, AnswerTable.classify(410))
        assertTrue("a retry of 410 would re-upload a recording the server retired", AnswerTable.classify(410) != Answer.Retry)
        assertEquals("a 5xx is the retry case, by contrast", Answer.Retry, AnswerTable.classify(503))
    }

    @Test
    fun `403 terms_outdated holds rather than deletes`() {
        // The account still owes an acceptance, so the recording must survive: the spec keeps
        // data on the terms hold, and the queue drains once the notice is accepted.
        assertEquals(Answer.Hold, AnswerTable.classify(403, termsOutdated = true))
        // Without the marker it stays an ordinary final refusal.
        assertEquals(Answer.Delete, AnswerTable.classify(403, termsOutdated = false))
    }

    @Test
    fun `5xx and anything else retries`() {
        for (status in listOf(500, 502, 503, 504, 301, 100)) {
            assertEquals("status $status", Answer.Retry, AnswerTable.classify(status))
        }
    }

    @Test
    fun `no answer at all retries`() {
        // A thrown request has no status. It says nothing about the recording.
        assertEquals(Answer.Retry, AnswerTable.classify(null))
    }
}
