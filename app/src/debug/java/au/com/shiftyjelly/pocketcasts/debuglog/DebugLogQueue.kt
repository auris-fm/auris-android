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

    /** Size now, for tests and the signed-out "keep only the newest" behaviour. */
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

    /** Puts drained lines back at the FRONT, in order — the signed-out re-queue. */
    fun restore(restored: List<DebugLogLine>) {
        synchronized(lock) {
            for (line in restored.asReversed()) {
                if (lines.size >= capacity) {
                    lines.removeLast()
                }
                lines.addFirst(line)
            }
        }
    }

    companion object {
        const val MAX_LINES = 2_000
    }
}
