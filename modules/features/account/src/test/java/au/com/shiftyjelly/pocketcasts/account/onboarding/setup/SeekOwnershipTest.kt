package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which seek owns the "in flight" flag when more than one is asked for. */
class SeekOwnershipTest {

    @Test
    fun `a seek is in flight until it reports back`() {
        val seek = SeekOwnership()

        val token = seek.begin()
        assertTrue(seek.isSeeking)

        seek.complete(token)
        assertFalse(seek.isSeeking)
    }

    @Test
    fun `an earlier seek completing does not clear a later one`() {
        val seek = SeekOwnership()

        val first = seek.begin()
        val second = seek.begin()
        seek.complete(first)

        assertTrue("the latest seek is still in flight", seek.isSeeking)

        seek.complete(second)
        assertFalse(seek.isSeeking)
    }

    @Test
    fun `the clip going away clears the flag and the old seek cannot touch the next one`() {
        val seek = SeekOwnership()
        val stale = seek.begin()

        seek.reset()
        assertFalse(seek.isSeeking)

        val fresh = seek.begin()
        seek.complete(stale)
        assertTrue(seek.isSeeking)

        seek.complete(fresh)
        assertFalse(seek.isSeeking)
    }
}
