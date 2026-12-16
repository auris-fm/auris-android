package au.com.shiftyjelly.pocketcasts.repositories.user

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The sign-out seam (@spec 1282b162): a hook that needs the still-valid credential runs before the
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
    fun `a hook's cancellation propagates instead of looking like a settled hook`() = runTest {
        // The fence catches Exception but must rethrow CancellationException, so a cancelled
        // sign-out is not reported as "the hook answered".
        val hooks = BeforeSignOutHooks()
        hooks.register { throw CancellationException("cancelled") }

        var propagated = false
        try {
            hooks.runAll()
        } catch (_: CancellationException) {
            propagated = true
        }

        assertTrue("cancellation propagates out of the fence", propagated)
    }
}
