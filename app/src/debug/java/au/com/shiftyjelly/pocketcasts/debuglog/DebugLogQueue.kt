package au.com.shiftyjelly.pocketcasts.debuglog

/**
 * The bounded queue (docs/specs/debug-log-upload.md): at most [capacity] lines, the oldest
 * dropped when full, the drop count reported with the next batch. [add] is O(1) under one
 * monitor — the logging thread never does more than an append.
 */
class DebugLogQueue(private val capacity: Int = MAX_LINES) {

    private val lock = Any()
    private val lines = ArrayDeque<DebugLogLine>(capacity)
    private var droppedCount = 0L

    fun add(line: DebugLogLine) {
        synchronized(lock) {
            if (lines.size >= capacity) {
                lines.removeFirst()
                droppedCount++
            }
            lines.addLast(line)
        }
    }

    /** Size now, for tests. */
    fun size(): Int = synchronized(lock) { lines.size }

    /**
     * Takes up to [maxLines] oldest lines and the number dropped since the last drain. The
     * dropped count moves with the drain: the next batch reports only later drops.
     */
    fun drain(maxLines: Int): Pair<List<DebugLogLine>, Long> = synchronized(lock) {
        val taken = ArrayList<DebugLogLine>(minOf(maxLines, lines.size))
        while (taken.size < maxLines && lines.isNotEmpty()) {
            taken.add(lines.removeFirst())
        }
        val dropped = droppedCount
        droppedCount = 0
        taken to dropped
    }

    /**
     * Puts the UNSENT tail of a one-batch-per-tick drain back at the front, before any
     * line added since. Only the sender calls this, between its own drain and the next,
     * so nothing interleaves. The tail is the OLDEST data: if lines were logged while the
     * send was in flight and the queue is full, the tail's oldest lines are dropped and
     * counted, and the newest queued lines survive — the same keep-newest rule as add().
     */
    fun pushBack(unsent: List<DebugLogLine>, restoreDropped: Long = 0) {
        synchronized(lock) {
            val keep = maxOf(0, capacity - lines.size)
            val droppedTail = unsent.size - keep
            // restoreDropped: drops the caller already counted (a drain zeroes the count
            // when it hands them out) come back with the lines they belong to, so a batch
            // put back whole still carries what was lost before it.
            droppedCount += droppedTail.toLong().coerceAtLeast(0) + restoreDropped.coerceAtLeast(0)
            for (line in unsent.takeLast(keep).reversed()) {
                lines.addFirst(line)
            }
        }
    }

    companion object {
        const val MAX_LINES = 2_000
    }
}
