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
 * Upload runs ONLY while a signed-in access token is available; with none, lines stay
 * queued (the queue keeps its newest lines) and no request leaves the device.
 */
class DebugLogUploader(
    private val queue: DebugLogQueue,
    private val transport: DebugLogTransport,
    private val batchFields: () -> DebugLogBatchFields,
    private val currentToken: () -> String?,
    private val refreshToken: () -> String?,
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
        // Signed out (on entry, or a sign-out or failed refresh before the send): never
        // touch the queue, so the newest lines stay queued and the drop count survives.
        if (currentToken().isNullOrBlank()) return
        val (lines, dropped) = queue.drain(DebugLogBatcher.MAX_LINES)
        if (lines.isEmpty()) return
        val (body, taken) = DebugLogBatcher.firstBatch(batchFields().copy(dropped = dropped), lines)
        val sent = sendWithRetry(body)
        if (!sent) {
            // The token vanished after the entry check (sign-out race, or a failed refresh
            // after a 401): the batch WAS drained, so it goes back whole — keep-newest —
            // with the drop count the drain took out, so the next batch still reports it.
            // A server 400 still drops: a poison batch must not loop.
            queue.pushBack(lines, restoreDropped = dropped)
        } else if (lines.size > taken) {
            // The tail was drained but not sent: back to the front, keep-newest.
            queue.pushBack(lines.subList(taken, lines.size))
        }
    }

    /**
     * One batch: at most the single unchanged retry the spec allows. Returns false only
     * when no token was available at send time — the batch never left, and the caller
     * puts it back.
     */
    private fun sendWithRetry(body: String): Boolean {
        spaceSends()
        val first = attempt(body)
        if (first == null) return false
        return when (first) {
            DebugLogSendDecision.ACCEPTED, DebugLogSendDecision.DROP -> true
            DebugLogSendDecision.RETRY, DebugLogSendDecision.REFRESH_AND_RETRY -> {
                spaceSends()
                attempt(body) != null
            }
        }
    }

    /** null when no token is available: nothing was sent, and no decision is recorded. */
    private fun attempt(body: String): DebugLogSendDecision? {
        lastSendAt.set(clock())
        val token = currentToken()
        if (token.isNullOrBlank()) {
            return null
        }
        val decision = try {
            DebugLogSendPolicy.decide(transport.post(body, token))
        } catch (e: java.io.IOException) {
            DebugLogSendDecision.RETRY
        }
        onDecision(decision, null, body.length)
        if (decision == DebugLogSendDecision.REFRESH_AND_RETRY) {
            refreshToken()
        }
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
