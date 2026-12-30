package au.com.shiftyjelly.pocketcasts.debuglog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DebugLogQueueTest {

    private fun line(n: Int) = DebugLogLine(ts = n.toLong(), level = "info", tag = "T", message = "m$n", requestId = null)

    @Test
    fun `a full queue drops the oldest and counts the drop`() {
        val queue = DebugLogQueue(capacity = 3)
        repeat(5) { queue.add(line(it)) }
        val (lines, dropped) = queue.drain(10)
        assertEquals(listOf("m2", "m3", "m4"), lines.map { it.message })
        assertEquals(2L, dropped)
    }

    @Test
    fun `the drop count moves with the drain`() {
        val queue = DebugLogQueue(capacity = 2)
        repeat(4) { queue.add(line(it)) }
        queue.drain(10)
        queue.add(line(9))
        val (_, dropped) = queue.drain(10)
        assertEquals(0L, dropped)
    }

    @Test
    fun `ten thousand adds finish promptly`() {
        val queue = DebugLogQueue(capacity = 2_000)
        val start = System.nanoTime()
        repeat(10_000) { queue.add(line(it)) }
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("10k adds took ${elapsedMs}ms", elapsedMs < 2_000)
    }
}
