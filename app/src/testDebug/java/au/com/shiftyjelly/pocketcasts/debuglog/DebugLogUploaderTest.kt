package au.com.shiftyjelly.pocketcasts.debuglog

import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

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

    private val clock = AtomicLong(0)
    private val sleeps = mutableListOf<Long>()

    private fun fields(dropped: Long = 0) = DebugLogBatchFields("i", "android", "1.0", "42", "c", dropped)

    private fun uploader(
        transport: DebugLogTransport,
        token: () -> String? = { "tok" },
        refresh: () -> String? = { "tok2" },
    ): DebugLogUploader = DebugLogUploader(
        queue = DebugLogQueue(),
        transport = transport,
        batchFields = ::fields,
        currentToken = token,
        refreshToken = refresh,
        clock = clock::get,
        sleeper = { sleeps.add(it) },
    )

    private fun line(message: String) = DebugLogLine(1, "info", "T", message, null)

    private fun tick() {
        clock.addAndGet(2_000) // every step of the fake clock clears the 1 s spacing
    }

    @Test
    fun `an accepted batch sends with the access token and every batch field`() {
        val transport = FakeTransport()
        val uploader = uploader(transport)
        uploader.testSend(listOf(line("hello")))
        assertEquals(1, transport.bodies.size)
        assertEquals("tok", transport.tokens[0])
        assertTrue(transport.bodies[0].contains("\"install_id\":\"i\""))
        assertTrue(transport.bodies[0].contains("\"commit\":\"c\""))
        assertTrue(transport.bodies[0].contains("\"message\":\"hello\""))
    }

    @Test
    fun `a transient failure is retried once, unchanged, after the spacing`() {
        val transport = FakeTransport(mutableListOf(null, 204))
        val uploader = uploader(transport)
        uploader.testSend(listOf(line("one")))
        assertEquals(2, transport.bodies.size)
        assertEquals(transport.bodies[0], transport.bodies[1])
        assertEquals(listOf(1_000L), sleeps)
    }

    @Test
    fun `a failed retry drops the batch`() {
        val transport = FakeTransport(mutableListOf(null, null))
        val uploader = uploader(transport)
        uploader.testSend(listOf(line("one")))
        assertEquals(2, transport.bodies.size)
    }

    @Test
    fun `a 4xx is dropped without a retry`() {
        val transport = FakeTransport(mutableListOf(413))
        val uploader = uploader(transport)
        uploader.testSend(listOf(line("one")))
        assertEquals(1, transport.bodies.size)
    }

    @Test
    fun `a 401 refreshes the token and re-sends once`() {
        val transport = FakeTransport(mutableListOf(401, 204))
        var refreshes = 0
        val uploader = uploader(transport, token = { if (refreshes > 0) "tok2" else "tok" }, refresh = { refreshes++; "tok2" })
        uploader.testSend(listOf(line("one")))
        assertEquals(1, refreshes)
        assertEquals(2, transport.bodies.size)
        assertEquals("tok2", transport.tokens[1])
    }

    @Test
    fun `signed out nothing is sent and the lines are restored`() {
        val transport = FakeTransport()
        val queue = DebugLogQueue()
        val uploader = DebugLogUploader(
            queue = queue,
            transport = transport,
            batchFields = ::fields,
            currentToken = { null },
            refreshToken = { "tok2" },
            clock = clock::get,
            sleeper = {},
        )
        queue.add(line("kept"))
        uploader.testSendFromQueue()
        assertEquals(0, transport.bodies.size)
        assertEquals(1, queue.size())
    }

    @Test
    fun `the dropped count travels with the batch`() {
        val transport = FakeTransport()
        val queue = DebugLogQueue(capacity = 2)
        repeat(4) { queue.add(line("l$it")) }
        val uploader = DebugLogUploader(
            queue = queue,
            transport = transport,
            batchFields = ::fields,
            currentToken = { "tok" },
            refreshToken = { "tok2" },
            clock = clock::get,
            sleeper = {},
        )
        uploader.testSendFromQueue()
        assertTrue(transport.bodies[0].contains("\"dropped\":2"))
    }
}
