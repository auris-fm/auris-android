package au.com.shiftyjelly.pocketcasts.voicecontrol.service

/**
 * The wall-clock bounds in these tests are hang guards, not timing assertions: correctness is
 * asserted in simulated time, and all the real-thread work completes in milliseconds when the
 * host runs it. This constant is one generous ceiling so a genuinely wedged subject fails the
 * suite instead of hanging it, on a loaded host as well as a quiet one.
 */
internal const val WEDGE_GUARD_MS: Long = 600_000L

/**
 * Waits for [condition] to hold under the shared wedge guard, failing with "stalled waiting for
 * [what]" when it does not. The wall-clock bound is a hang guard, not a timing assertion (see
 * [WEDGE_GUARD_MS]): every wait that ends on expiry has to say what it was waiting for, so a
 * wedge and a real regression read differently.
 *
 * [pump] runs once per pass, before the poll sleep, for waiters whose condition needs a looper,
 * a virtual scheduler or a capture read to make progress. [detail] is evaluated only on expiry
 * and appended to the failure, for a diagnostic state the waiter can report. Inline so a suspend
 * caller's lambdas may suspend (a `yield()` pump) in the caller's own coroutine context.
 */
internal inline fun awaitWedgeGuarded(
    what: String,
    pollMs: Long = 20,
    detail: () -> String = { "" },
    pump: () -> Unit = {},
    condition: () -> Boolean,
) {
    val deadline = System.currentTimeMillis() + WEDGE_GUARD_MS
    while (!condition()) {
        if (System.currentTimeMillis() > deadline) {
            val extra = detail().let { if (it.isEmpty()) "" else "; $it" }
            throw AssertionError("stalled waiting for $what after ${WEDGE_GUARD_MS}ms of real time$extra")
        }
        pump()
        Thread.sleep(pollMs)
    }
}
