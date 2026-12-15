package au.com.shiftyjelly.pocketcasts.voicecontrol.upload.account

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The 401 staleness fence, against a session that rotates.
 *
 * A `401` may be answering a bearer that is no longer current: a refresh that landed while the
 * request was in flight, a signed-out session, a switched account. Committing effects on such a
 * rejection would punish the user for a response that says nothing about the session they hold
 * now — clearing their sharing consent or deleting local data because a *previous* token was
 * refused.
 *
 * The fence therefore reads the session's token at the moment the rejection is handled, with a
 * suspending read, and compares it against the bearer the refused request carried. These controls
 * pin the comparison itself and the one property that matters: a token that has since been
 * refreshed must not count as committed.
 */
class AccountSessionStalenessFenceTest {

    /** The session as the fence sees it: one suspend read, no shadow copy. */
    private class Session(var token: String?) {
        var reads = 0
            private set

        suspend fun readForFence(): String? {
            reads++
            return token
        }
    }

    private fun committed(session: Session, refusedBearer: String): Boolean = runBlocking {
        "Bearer " + (session.readForFence() ?: "") == refusedBearer
    }

    @Test
    fun `a rejection answering the current session commits`() {
        val session = Session("access-1")

        assertEquals(true, committed(session, "Bearer access-1"))
    }

    @Test
    fun `a rejection answering a token that has since been refreshed does not commit`() = runBlocking {
        val session = Session("access-1")
        // The request is in flight carrying access-1; the session rotates before the 401 is handled.
        val refusedBearer = "Bearer " + session.readForFence()
        session.token = "access-2"

        assertEquals(
            "a 401 for a superseded token must commit nothing",
            false,
            committed(session, refusedBearer),
        )
    }

    @Test
    fun `a rejection answering a signed-out session does not commit`() {
        val session = Session("access-1")
        val refusedBearer = "Bearer access-1"
        session.token = null

        assertEquals(false, committed(session, refusedBearer))
    }

    @Test
    fun `the fence reads the session rather than a remembered copy`() = runBlocking {
        val session = Session("access-1")
        committed(session, "Bearer access-1")
        session.token = "access-2"
        committed(session, "Bearer access-1")

        assertEquals("each fence answers from the session's state now", 2, session.reads)
    }
}
