package au.com.shiftyjelly.pocketcasts.debuglog

import android.util.Log
import java.util.concurrent.atomic.AtomicLong
import timber.log.Timber

/**
 * The sender (docs/specs/debug-log-upload.md). All the expensive work lives here, on the
 * sender's own thread: redaction, the 2 KiB cut, serialisation, the 5-second timer, the
 * background flush, the ≥1 s send spacing, the single retry of a transient failure, and
 * the 401 refresh-and-resend-once. Never retries more than once, never surfaces anything.
 *
 * The staging route is unauthenticated: no token is looked up and no Authorization
 * header is ever sent, signed in or not.
 */
class DebugLogUploader(
    private val queue: DebugLogQueue,
    private val transport: DebugLogTransport,
    private val batchFields: () -> DebugLogBatchFields,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    private val onDecision: (DebugLogSendDecision, Int?, Int) -> Unit = { _, _, _ -> },
) : Runnable {

    private val lastSendAt = AtomicLong(Long.MIN_VALUE / 2)

    /** Called when the app moves to the background: the queued lines go out immediately. */
    fun requestFlush() {
        wake()
    }

    // The wake signal: offer() when a background flush is due, poll(5 s) as the timer.
    private val wakeSignal = java.util.concurrent.LinkedBlockingQueue<Unit>()

    private fun wake() {
        wakeSignal.offer(Unit)
    }

    override fun run() {
        while (true) {
            try {
                if (queue.size() > 0) {
                    drainAndSend()
                }
            } catch (t: Throwable) {
                Timber.w(t, "debug log upload loop")
            }
            // The 5-second tick, cut short by a background flush.
            wakeSignal.poll(SEND_INTERVAL_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }

    /**
     * Sends ONE batch: the head of the queue, up to the line or byte limit. The rest of
     * the queue waits for the next tick, so the send spacing holds by construction and a
     * full queue drains about ten ticks after the last line was logged.
     */
    internal fun drainAndSend() {
        val (lines, dropped) = queue.drain(DebugLogBatcher.MAX_LINES)
        if (lines.isEmpty()) return
        val (body, taken) = DebugLogBatcher.firstBatch(batchFields().copy(dropped = dropped), lines)
        val sent = sendWithRetry(body)
        if (!sent) {
            // The single retry failed too: the batch WAS drained, so it goes back whole —
            // keep-newest — with the drop count the drain took out, so the next batch
            // still reports it. A server 4xx still drops: a poison batch must not loop.
            queue.pushBack(lines, restoreDropped = dropped)
        } else if (lines.size > taken) {
            // The tail was drained but not sent: back to the front, keep-newest.
            queue.pushBack(lines.subList(taken, lines.size))
        }
    }

    /**
     * One batch: at most the single unchanged retry the spec allows.
     */
    private fun sendWithRetry(body: String): Boolean {
        spaceSends()
        val first = attempt(body)
        return when (first) {
            DebugLogSendDecision.ACCEPTED, DebugLogSendDecision.DROP -> true
            DebugLogSendDecision.RETRY -> {
                spaceSends()
                attempt(body) == DebugLogSendDecision.ACCEPTED
            }
        }
    }

    private fun attempt(body: String): DebugLogSendDecision {
        lastSendAt.set(clock())
        val decision = try {
            DebugLogSendPolicy.decide(transport.post(body))
        } catch (e: java.io.IOException) {
            DebugLogSendDecision.RETRY
        }
        onDecision(decision, null, body.length)
        return decision
    }

    /** Two sends are always at least [MIN_SEND_SPACING_MS] apart. */
    private fun spaceSends() {
        val since = clock() - lastSendAt.get()
        if (since < MIN_SEND_SPACING_MS) {
            sleeper(MIN_SEND_SPACING_MS - since)
        }
    }

    companion object {
        const val SEND_INTERVAL_MS = 5_000L
        const val MIN_SEND_SPACING_MS = 1_000L
    }
}
