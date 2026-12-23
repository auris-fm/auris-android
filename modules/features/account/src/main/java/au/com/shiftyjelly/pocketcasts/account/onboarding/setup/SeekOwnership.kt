package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

/**
 * Which seek owns the "in flight" flag when more than one is asked for.
 *
 * The player's flag must stay up until the *latest* seek lands: an earlier seek completing must not
 * clear it, and the latest one clears it however it ended, because the step then reads the position
 * and a seek that did not land cannot confirm anything.
 */
class SeekOwnership {
    var latestToken: Int = 0
        private set

    var isSeeking: Boolean = false
        private set

    /** A seek was asked for; it now owns the flag. */
    fun begin(): Int {
        latestToken += 1
        isSeeking = true
        return latestToken
    }

    /** A seek reported back. Only the latest one decides. */
    fun complete(token: Int) {
        if (token != latestToken) return
        isSeeking = false
    }

    /** The clip went away; nothing is in flight any more. */
    fun reset() {
        latestToken += 1
        isSeeking = false
    }
}
