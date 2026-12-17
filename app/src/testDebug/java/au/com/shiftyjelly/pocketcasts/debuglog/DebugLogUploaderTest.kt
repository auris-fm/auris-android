package au.com.shiftyjelly.pocketcasts.debuglog

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        val released = CountDownLatch(1)
        val enteredPost = CountDownLatch(1)

        override fun post(body: String, bearerToken: String): Int {
            enteredPost.countDown()
            released.await()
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
    fun `signed out nothing is sent, the drain never happens`() {
        val transport = FakeTransport()
        val queue = DebugLogQueue(capacity = 2)
        repeat(3) { queue.add(line("l$it")) } // one dropped
        uploader(queue, transport, token = { null }).drainAndSend()
        assertEquals(0, transport.bodies.size)
        // Newest lines intact, drop count intact for the next signed-in tick.
        assertEquals(2, queue.size())
        val (kept, dropped) = queue.drain(DebugLogQueue.MAX_LINES)
        assertEquals(listOf("l1", "l2"), kept.map { it.message })
        assertEquals(1L, dropped)
    }

    @Test
    fun `a token that vanishes mid-send puts the batch back, it is not dropped`() {
        // A gated transport: the entry check sees a token, the attempt sees none — the
        // sign-out race (or a failed refresh after a 401).
        var tokensLeft = 1
        val transport = FakeTransport()
        val queue = DebugLogQueue()
        repeat(3) { queue.add(line("l$it")) }
        uploader(queue, transport, token = { if (tokensLeft-- > 0) "tok" else null }).drainAndSend()
        assertEquals("nothing was sent", 0, transport.bodies.size)
        // The whole batch is back at the head, none of it dropped: the drain happened,
        // so only the queue holds it now.
        val (kept, dropped) = queue.drain(DebugLogQueue.MAX_LINES)
        assertEquals(listOf("l0", "l1", "l2"), kept.map { it.message })
        assertEquals(0L, dropped)
    }

    @Test
    fun `a mid-send sign-out restores the drop count with the batch`() {
        var tokensLeft = 1
        val transport = FakeTransport()
        val queue = DebugLogQueue(capacity = 2)
        repeat(4) { queue.add(line("l$it")) } // two evicted at add time
        uploader(queue, transport, token = { if (tokensLeft-- > 0) "tok" else null }).drainAndSend()
        assertEquals("nothing was sent", 0, transport.bodies.size)
        // The next, signed-in tick must carry the batch WITH the two drops it owes.
        tokensLeft = 1
        uploader(queue, transport).drainAndSend()
        assertEquals(1, transport.bodies.size)
        assertTrue(transport.bodies[0].contains("\"dropped\":2"))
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
        try {
            // Queued BEFORE the thread starts, so the sender's first loop pass drains and
            // posts without waiting on the 5-second tick — a start-then-queue order can
            // park the sender in the tick poll for as long as the post latch waits.
            queue.add(line("trigger"))
            thread.start()
            // The sender must be parked inside its post before the logging begins.
            assertTrue("sender never reached post", stalled.enteredPost.await(10, java.util.concurrent.TimeUnit.SECONDS))
            Timber.plant(DebugLogSink(queue, clock::get) { null })
            val start = System.nanoTime()
            repeat(10_000) { Timber.tag("T").i("line $it") }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            assertTrue("10k logs took ${elapsedMs}ms", elapsedMs < 2_000)
        } finally {
            Timber.uprootAll()
            stalled.released.countDown()
        }
    }

    @Test
    fun `a full queue goes out one batch per tick`() {
        val transport = FakeTransport()
        val queue = DebugLogQueue()
        repeat(450) { queue.add(line("l$it")) } // three batches by line count
        val uploader = uploader(queue, transport)
        uploader.drainAndSend()
        assertEquals(1, transport.bodies.size)
        val afterFirst = queue.size()
        uploader.drainAndSend()
        assertEquals(2, transport.bodies.size)
        uploader.drainAndSend()
        assertEquals(3, transport.bodies.size)
        assertEquals(0, queue.size())
        assertTrue(afterFirst > 0)
        // The three batches together carried every line exactly once.
        assertEquals(450, transport.bodies.sumOf { it.split("\"message\":\"l").size - 1 })
    }

    @Test
    fun `the tail of a byte-split batch waits for the next tick`() {
        val transport = FakeTransport()
        val queue = DebugLogQueue(capacity = 2_000)
        repeat(200) {
            queue.add(DebugLogLine(1_000L, "info", "T", "y".repeat(2_000), "request-id-$it", cut = true))
        }
        repeat(5) { queue.add(line("m$it")) } // would overflow 200 lines, forcing a split
        val uploader = uploader(queue, transport)
        uploader.drainAndSend()
        assertEquals(1, transport.bodies.size)
        // The byte-split tail is back at the front, ahead of the lines logged since,
        // and nothing is lost (the queue had room for all of it).
        assertEquals(143, queue.size()) // 200 - the lines the byte limit let into the batch
        val (kept, dropped) = queue.drain(DebugLogQueue.MAX_LINES)
        assertEquals(0L, dropped)
        assertTrue(kept.dropLast(5).all { it.message.startsWith("y") })
        assertEquals(listOf("m0", "m1", "m2", "m3", "m4"), kept.takeLast(5).map { it.message })
    }

    @Test
    fun `a token that goes null before the next tick leaves the queue untouched`() {
        val transport = FakeTransport()
        val queue = DebugLogQueue(capacity = 2)
        repeat(3) { queue.add(line("l$it")) } // one dropped
        uploader(queue, transport, token = { null }).drainAndSend()
        assertEquals(0, transport.bodies.size)
        assertEquals(2, queue.size())
        val (kept, dropped) = queue.drain(DebugLogQueue.MAX_LINES)
        assertEquals(listOf("l1", "l2"), kept.map { it.message })
        assertEquals(1L, dropped)
    }

    @Test
    fun `a full queue during the send keeps the newest lines`() {
        // Byte-heavy lines make the batch split, so a drained-but-unsent tail exists for
        // pushBack. A transient failure forces the retry, and the retry's spacing sleep is
        // where the logger refills the queue (the clock is frozen, so the sleep is due).
        val transport = object : DebugLogTransport {
            var first = true
            var taken = -1
            val postCount: Int get() = if (first) 0 else 1
            override fun post(body: String, bearerToken: String): Int {
                if (first) {
                    first = false
                    throw java.io.IOException("no connection")
                }
                taken = body.split("\"message\":\"y").size - 1
                return 204
            }
        }
        val queue = DebugLogQueue(capacity = 2_000)
        repeat(2_000) { queue.add(line("y".repeat(2_000))) } // ~62 lines fit in one batch
        val uploader = DebugLogUploader(
            queue = queue,
            transport = transport,
            batchFields = { DebugLogBatchFields("i", "android", "1.0", "42", "c", 0) },
            currentToken = { "tok" },
            refreshToken = { "tok2" },
            clock = { 0L }, // frozen: the retry spacing never passes, so the send stalls
            sleeper = {
                // While the sender waits out its spacing, the logger fills the queue.
                repeat(2_000) { queue.add(line("new$it")) }
            },
        )
        // With ~2 KiB per line the byte limit lets about 62 of the drained 200
        // (DebugLogBatcher.MAX_LINES per tick) into the batch; taken is exactly what
        // firstBatch carried.
        uploader.drainAndSend()
        val taken = transport.taken
        // The batch went out from the old lines; the drained-but-unsent tail then found the
        // queue full at 2,000 new lines, so NONE of the tail survives (keep-newest) and the
        // drop count is add()'s 1,800 evictions plus the whole unsent tail.
        assertEquals(1, transport.postCount)
        assertEquals(2_000, queue.size())
        val (kept, dropped) = queue.drain(DebugLogQueue.MAX_LINES)
        assertEquals(2_000, kept.size)
        assertTrue(kept.all { it.message.startsWith("new") })
        assertEquals(1_800 + (DebugLogBatcher.MAX_LINES - taken).toLong(), dropped)
    }

    @Test
    fun `the wire carries ts as a string`() {
        val transport = FakeTransport()
        val queue = DebugLogQueue()
        queue.add(DebugLogLine(ts = 1_000L, level = "info", tag = "T", message = "hello", requestId = null))
        uploader(queue, transport).drainAndSend()
        assertTrue(transport.bodies[0].contains("\"ts\":\"1970-01-01T00:00:01.000Z\""))
        assertFalse(transport.bodies[0].contains("\"ts\":1970"))
    }
}
