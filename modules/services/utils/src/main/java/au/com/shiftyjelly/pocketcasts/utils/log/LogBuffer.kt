package au.com.shiftyjelly.pocketcasts.utils.log

import android.util.Log
import au.com.shiftyjelly.pocketcasts.utils.FileUtil
import java.io.File
import java.io.FileWriter
import java.io.IOException
import java.io.OutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.IllegalFormatException
import java.util.Locale
import timber.log.Timber

object LogBuffer {

    const val TAG_PLAYBACK = "Playback"
    const val TAG_CRASH = "Crash"
    const val TAG_BACKGROUND_TASKS = "BgTask"
    const val TAG_RX_JAVA_DEFAULT_ERROR_HANDLER = "RxJavaDefaultErrorHandler"
    const val TAG_SUBSCRIPTIONS = "Subscriptions"
    const val TAG_INVALID_STATE = "InvalidState"
    const val TAG_CONNECTIVITY = "Connectivity"
    const val TAG_DOWNLOAD = "Download"

    private const val TAG_LOG_BUFFER = "LogBuffer"
    private const val LOG_FILE_NAME = "debug.log"
    private const val LOG_BACKUP_FILE_NAME = "debug.log.1"

    private val LOG_FILE_DATE_FORMAT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("dd/M HH:mm:ss.SSS", Locale.US)
    private const val FILE_MAX_SIZE_BYTES = (200 * 1024).toLong()

    private var logPath: String? = null
    private var logBackupPath: String? = null

    /**
     * True while a LogBuffer line is being re-emitted to Timber, so [LogBufferTree] does not
     * write that same line into the file a second time.
     */
    private val emittingToTimber = ThreadLocal<Boolean>()

    fun setup(dirPath: String) {
        val dirFile = File(dirPath)
        if (!dirFile.exists()) {
            dirFile.mkdirs()
        }
        logPath = File(dirPath, LOG_FILE_NAME).absolutePath
        logBackupPath = File(dirPath, LOG_BACKUP_FILE_NAME).absolutePath
    }

    /**
     * Runs [block] while no line is written and no file rotated: the same monitor [add] holds.
     * A reader of the log files (the feedback attachment) takes it so a rotation between its
     * length check and its read cannot leave it with a partial file or a line seen twice.
     */
    @Synchronized
    fun <T> locked(block: () -> T): T = block()

    @Synchronized
    private fun add(message: String?) {
        val path = logPath
        val backupPath = logBackupPath
        if (message.isNullOrEmpty() || path == null || backupPath == null) {
            return
        }

        try {
            val logFile = File(path)
            var exists = logFile.exists()
            if (exists && logFile.length() > FILE_MAX_SIZE_BYTES) {
                val logBackupFile = File(backupPath)
                if (logBackupFile.exists()) {
                    logBackupFile.delete()
                }
                logFile.renameTo(logBackupFile)
                exists = false
            }

            FileWriter(logPath, exists).use { writer ->
                writer.write(message)
                writer.write("\n")
                writer.flush()
            }
        } catch (e: IOException) {
            // Not Timber: LogBufferTree writes every Timber line back through add(), so a
            // failing write reported through Timber would recurse until StackOverflowError.
            Log.w(TAG_LOG_BUFFER, "Unable to write log buffer $path", e)
        }
    }

    fun output(out: OutputStream) {
        val path = logPath
        val backupPath = logBackupPath
        if (path == null || backupPath == null) {
            return
        }
        try {
            val logFile = File(path)
            val logBackupFile = File(backupPath)
            if (logBackupFile.exists()) {
                FileUtil.readFileTo(logBackupFile, out)
            }
            if (logFile.exists()) {
                FileUtil.readFileTo(logFile, out)
            }
        } catch (e: IOException) {
            Timber.w(e, "Unable to output log buffer to file %s", path)
        }
    }

    fun i(tag: String, message: String, vararg args: Any) {
        addLog(Log.INFO, tag, null, message, *args)
    }

    fun i(tag: String, throwable: Throwable, message: String, vararg args: Any) {
        addLog(Log.INFO, tag, throwable, message, *args)
    }

    fun w(tag: String, message: String, vararg args: Any) {
        addLog(Log.WARN, tag, null, message, *args)
    }

    fun e(tag: String, message: String, vararg args: Any) {
        addLog(Log.ERROR, tag, null, message, *args)
    }

    fun e(tag: String, throwable: Throwable, message: String, vararg args: Any) {
        addLog(Log.ERROR, tag, throwable, message, *args)
    }

    fun addLog(priority: Int, tag: String, throwable: Throwable?, message: String?, vararg args: Any) {
        var logMessage = message
        if (logMessage != null && logMessage.isEmpty()) {
            logMessage = null
        }
        if (logMessage == null) {
            if (throwable == null) {
                return
            }
            logMessage = getStackTraceString(throwable)
        } else {
            if (args.isNotEmpty()) {
                logMessage = logMessage.formatCatching(*args)
            }
            if (throwable != null) {
                logMessage += "\n" + getStackTraceString(throwable)
            }
        }

        emitToTimber(priority, tag, "$tag: $logMessage")
        add("${prefix(priority)}${LOG_FILE_DATE_FORMAT.format(LocalDateTime.now())} $logMessage")
    }

    /** Emits a LogBuffer line to Timber; [LogBufferTree] skips what this emits. */
    private fun emitToTimber(priority: Int, tag: String, message: String) {
        val wasEmitting = emittingToTimber.get()
        emittingToTimber.set(true)
        try {
            when (priority) {
                Log.DEBUG -> Timber.tag(tag).d("%s", message)
                Log.INFO -> Timber.tag(tag).i("%s", message)
                Log.WARN -> Timber.tag(tag).w("%s", message)
                Log.ERROR -> Timber.tag(tag).e("%s", message)
            }
        } finally {
            emittingToTimber.set(wasEmitting)
        }
    }

    /**
     * Writes one Timber line (info and above) to the log file. Called by [LogBufferTree] for
     * every Timber call in the app, so the attached log holds Timber's lines in every build
     * type. A line LogBuffer itself emitted is not written again.
     */
    fun writeTimberLine(priority: Int, message: String, throwable: Throwable?) {
        if (priority < Log.INFO || emittingToTimber.get() == true) {
            return
        }
        val text = when {
            message.isEmpty() && throwable == null -> return
            message.isEmpty() -> getStackTraceString(throwable!!)
            throwable != null -> message + "\n" + getStackTraceString(throwable)
            else -> message
        }
        add("${prefix(priority)}${LOG_FILE_DATE_FORMAT.format(LocalDateTime.now())} $text")
    }

    private fun prefix(priority: Int): String = when (priority) {
        Log.DEBUG -> "D "
        Log.INFO -> "I "
        Log.WARN -> "W "
        Log.ERROR -> "E "
        else -> ""
    }

    private fun getStackTraceString(t: Throwable): String {
        // Don't replace this with Log.getStackTraceString() - it hides
        // UnknownHostException, which is not what we want.
        val sw = StringWriter(256)
        val pw = PrintWriter(sw, false)
        t.printStackTrace(pw)
        pw.flush()
        return sw.toString()
    }

    private fun String.formatCatching(vararg args: Any) = try {
        this.format(*args)
    } catch (e: IllegalFormatException) {
        // Return the string without the arguments, including the error
        val errorDetails = "Unable to format log message with args ${args.contentToString()}"
        Timber.e(e, errorDetails)
        "$this ($errorDetails)"
    }
}
