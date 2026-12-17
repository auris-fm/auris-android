package au.com.shiftyjelly.pocketcasts.debuglog

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import timber.log.Timber

class DebugLogUploaderTest {

    private class FakeTransport(
        private val answers: MutableList<Int?> = mutableListOf(204),
    ) : DebugLogTransport {
        val bodies = mutableListOf<String>()
        val tokens = mutableListOf<String>()

        @Throws(java.io.IOException::class)
        override fun post(body: String, bearerToken: String): Int {
            bodies.add(body)
            tokens.add(bearerToken)
            if (answers.isEmpty()) return 204
            val next = answers.removeFirst()
            if (next == null) throw java.io.IOException("no connection")
            return next
        }
    }

    private class StalledTransport : DebugLogTransport {
        val latch = CountDownLatch(1)
        var posts = 0

        override fun post(body: String, bearerToken: String): Int {
            posts++
            latch.await()
            return 204
        }
    }

    private val clock = AtomicLong(0)
    private val sleeps = mutableListOf<Long>()

    private fun fields(dropped: Long = 0) = DebugLogBatchFields("i", "android", "1.0", "42", "c", dropped)

    private fun uploader(
        queue: DebugLogQueue,
        transport: DebugLogTransport,
        token: () -> String? = { "tok" },
        refresh: () -> String? = { "tok2" },
    ): DebugLogUploader = DebugLogUploader(
        queue = queue,
        transport = transport,
        batchFields = ::fields,
        currentToken = token,
        refreshToken = refresh,
        clock = clock::get,
        sleeper = { sleeps.add(it) },
    )

    private fun line(message: String) = DebugLogLine(1, "info", "T", message, null)

    /** Every fake-clock step clears the 1 s spacing, so retries never wait twice. */
    private fun tick() {
        clock.addAndGet(2_000)
    }

    @Test
    fun `an accepted batch sends with the access token and every batch field`() {
        val transport = FakeTransport()
        val queue = DebugLogQueue()
        queue.add(line("hello"))
        uploader(queue, transport).drainAndSend()
        assertEquals(1, transport.bodies.size)
        assertEquals("tok", transport.tokens[0])
        assertTrue(transport.bodies[0].contains("\"install_id\":\"i\""))
        assertTrue(transport.bodies[0].contains("\"commit\":\"c\""))
        assertTrue(transport.bodies[0].contains("\"message\":\"hello\""))
    }

    @Test
    fun `a transient failure is retried once, unchanged, after the spacing`() {
        val transport = FakeTransport(mutableListOf(null, 204))
        val queue = DebugLogQueue()
        queue.add(line("one"))
        val uploader = uploader(queue, transport)
        tick()
        uploader.drainAndSend()
        assertEquals(2, transport.bodies.size)
        assertEquals(transport.bodies[0], transport.bodies[1])
        assertEquals(listOf(1_000L), sleeps)
    }

    @Test
    fun `a failed retry drops the batch`() {
        val transport = FakeTransport(mutableListOf(null, null))
        val queue = DebugLogQueue()
        queue.add(line("one"))
        uploader(queue, transport).drainAndSend()
        assertEquals(2, transport.bodies.size)
    }

    @Test
    fun `a 4xx is dropped without a retry`() {
        val transport = FakeTransport(mutableListOf(413))
        val queue = DebugLogQueue()
        queue.add(line("one"))
        uploader(queue, transport).drainAndSend()
        assertEquals(1, transport.bodies.size)
    }

    @Test
    fun `a 401 refreshes the token and re-sends once`() {
        val transport = FakeTransport(mutableListOf(401, 204))
        val queue = DebugLogQueue()
        queue.add(line("one"))
        var refreshes = 0
        val uploader = uploader(
            queue,
            transport,
            token = { if (refreshes > 0) "tok2" else "tok" },
            refresh = { refreshes++; "tok2" },
        )
        tick()
        uploader.drainAndSend()
        assertEquals(1, refreshes)
        assertEquals(2, transport.bodies.size)
        assertEquals("tok2", transport.tokens[1])
    }

    @Test
    fun `signed out nothing is sent and the lines are restored`() {
        val transport = FakeTransport()
        val queue = DebugLogQueue()
        queue.add(line("kept"))
        uploader(queue, transport, token = { null }).drainAndSend()
        assertEquals(0, transport.bodies.size)
        assertEquals(1, queue.size())
    }

    @Test
    fun `the dropped count travels with the batch`() {
        val transport = FakeTransport()
        val queue = DebugLogQueue(capacity = 2)
        repeat(4) { queue.add(line("l$it")) }
        uploader(queue, transport).drainAndSend()
        assertTrue(transport.bodies[0].contains("\"dropped\":2"))
    }

    @Test
    fun `ten thousand log calls never block while a send is stalled`() {
        val stalled = StalledTransport()
        val queue = DebugLogQueue()
        val uploader = uploader(queue, stalled)
        val thread = Thread(uploader, "stalled-upload")
        thread.isDaemon = true
        thread.start()
        queue.add(line("trigger"))
        // Wait until the sender is parked inside its post.
        while (stalled.posts == 0) Thread.yield()
        Timber.plant(
            DebugLogSink(queue, clock::get) { null },
        )
        val start = System.nanoTime()
        repeat(10_000) { Timber.tag("T").i("line $it") }
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("10k logs took ${elapsedMs}ms", elapsedMs < 2_000)
        stalled.latch.countDown()
    }
}
