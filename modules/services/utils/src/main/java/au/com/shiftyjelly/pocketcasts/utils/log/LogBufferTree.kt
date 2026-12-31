package au.com.shiftyjelly.pocketcasts.utils.log

import timber.log.Timber

/**
 * Writes Timber's info and above lines to [LogBuffer], so the rotating `debug.log` the feedback
 * report attaches holds the app's Timber lines in every build type, release included
 * (feedback-and-error-triage.md). Lines below info are not written.
 */
class LogBufferTree : Timber.Tree() {
    override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
        LogBuffer.writeTimberLine(priority, message, t)
    }
}
