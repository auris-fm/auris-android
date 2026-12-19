package au.com.shiftyjelly.pocketcasts.repositories.user

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The sign-out seam (the sign-out ordering rule): a hook that needs the still-valid credential runs before the
 * account is removed, and no hook — slow, failing or cancelled — may stall or corrupt the sign-out.
 */
class BeforeSignOutHooksTest {

    @Test
    fun `hooks run in registration order`() = runTest {
        val hooks = BeforeSignOutHooks()
        val order = mutableListOf<String>()
        hooks.register { order += "first" }
        hooks.register { order += "second" }

        hooks.runAll()

        assertEquals(listOf("first", "second"), order)
    }

    @Test
    fun `a hook that never returns is cut off so sign-out can finish`() = runTest {
        val hooks = BeforeSignOutHooks()
        val reached = mutableListOf<String>()
        hooks.register { awaitCancellation() } // never returns on its own
        hooks.register { reached += "after" }

        // Virtual time: the timeout expires without real waiting.
        hooks.runAll()

        assertTrue("the hung hook is abandoned and the next one still runs", reached == listOf("after"))
    }

    @Test
    fun `a throwing hook does not stop the others`() = runTest {
        val hooks = BeforeSignOutHooks()
        val reached = mutableListOf<String>()
        hooks.register { throw IllegalStateException("boom") }
        hooks.register { reached += "after" }

        hooks.runAll()

        assertEquals(listOf("after"), reached)
    }

    @Test
    fun `a hook's own cancellation counts as a failed hook while sign-out runs`() = runTest {
        // A stray withTimeout inside a future hook must not leave the account signed in: with the
        // sign-out itself still active, that CancellationException is a failed hook, and the next
        // hook runs.
        val hooks = BeforeSignOutHooks()
        val reached = mutableListOf<String>()
        hooks.register { throw CancellationException("a hook's own timeout") }
        hooks.register { reached += "after" }

        hooks.runAll()

        assertEquals(listOf("after"), reached)
    }

    @Test
    fun `cancelling the sign-out stops the fence instead of running the next hook`() = runTest {
        val hooks = BeforeSignOutHooks()
        val reached = mutableListOf<String>()
        hooks.register { awaitCancellation() }
        hooks.register { reached += "after" }

        val signingOut = launch(start = CoroutineStart.UNDISPATCHED) {
            hooks.runAll()
        }
        signingOut.cancel()
        signingOut.join()

        assertTrue("cancellation propagates: the later hook never runs", reached.isEmpty())
        assertTrue("and the job is cancelled", signingOut.isCancelled)
    }
}
