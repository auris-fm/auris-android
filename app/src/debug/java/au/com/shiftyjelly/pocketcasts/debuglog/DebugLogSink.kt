package au.com.shiftyjelly.pocketcasts.debuglog

import timber.log.Timber

/**
 * The staging sink (docs/specs/debug-log-upload.md): one Timber tree that appends every
 * info-and-above line to the bounded queue and does NOTHING else on the logging thread —
 * redaction, cutting and serialisation all run on the sender's thread. Debug and verbose
 * lines stay on the device.
 */
class DebugLogSink(
    private val queue: DebugLogQueue,
    private val clock: () -> Long,
    private val requestId: () -> String?,
) : Timber.Tree() {

    override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
        val level = when (priority) {
            android.util.Log.WARN -> "warn"
            android.util.Log.ERROR, android.util.Log.ASSERT -> "error"
            else -> if (priority >= android.util.Log.INFO) "info" else return
        }
        val fullMessage = if (t != null) "$message\n" + t.stackTraceToString() else message
        queue.add(
            DebugLogLine(
                ts = clock(),
                level = level,
                tag = tag ?: "App",
                message = fullMessage,
                requestId = requestId(),
            ),
        )
    }
}
