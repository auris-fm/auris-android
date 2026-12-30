package au.com.shiftyjelly.pocketcasts.debuglog

import android.util.Log
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import timber.log.Timber

class DebugLogSinkTest {

    private val clock = AtomicLong(1_000)

    private fun sink(requestId: String? = null): Pair<DebugLogSink, DebugLogQueue> {
        val queue = DebugLogQueue()
        return DebugLogSink(queue, clock::get) { requestId } to queue
    }

    private fun plantLog(priority: Int, tag: String, message: String, sink: Timber.Tree) {
        Timber.uprootAll()
        Timber.plant(sink)
        if (priority == Log.WARN) Timber.tag(tag).w(message) else Timber.tag(tag).i(message)
    }

    @Test
    fun `info and above are queued with the turn's request id`() {
        val (sink, queue) = sink(requestId = "turn-9")
        plantLog(Log.INFO, "VoicePipeline", "hello", sink)
        val (lines, _) = queue.drain(10)
        assertEquals(1, lines.size)
        assertEquals("info", lines[0].level)
        assertEquals("VoicePipeline", lines[0].tag)
        assertEquals("turn-9", lines[0].requestId)
    }

    @Test
    fun `debug-level lines are never queued`() {
        val (sink, queue) = sink()
        Timber.uprootAll()
        Timber.plant(sink)
        Timber.tag("T").d("chatter")
        assertEquals(0, queue.drain(10).first.size)
    }

    @Test
    fun `warn and error map to their levels`() {
        val (sink, queue) = sink()
        Timber.uprootAll()
        Timber.plant(sink)
        Timber.tag("T").w("careful")
        Timber.tag("T").e("bad")
        val (lines, _) = queue.drain(10)
        assertEquals(listOf("warn", "error"), lines.map { it.level })
    }

    @Test
    fun `a throwable appends its stack trace to the message`() {
        val (sink, queue) = sink()
        Timber.uprootAll()
        Timber.plant(sink)
        Timber.tag("T").e(IllegalStateException("boom"), "failed")
        val (lines, _) = queue.drain(10)
        assertTrue(lines[0].message.contains("failed"))
        assertTrue(lines[0].message.contains("boom"))
    }

    @Test
    fun `ten thousand log calls never block meaningfully`() {
        val (sink, queue) = sink()
        Timber.uprootAll()
        Timber.plant(sink)
        val start = System.nanoTime()
        repeat(10_000) { Timber.tag("T").i("line $it") }
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("10k logs took ${elapsedMs}ms", elapsedMs < 2_000)
        assertTrue(queue.size() > 0)
    }
}
