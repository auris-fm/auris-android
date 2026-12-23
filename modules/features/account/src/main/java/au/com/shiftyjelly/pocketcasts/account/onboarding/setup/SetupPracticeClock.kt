package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

/**
 * The clock the practice step's live line shows: m:ss, never negative (for example "00:08").
 */
object SetupPracticeClock {

    fun format(positionSeconds: Double): String {
        val total = if (positionSeconds > 0) positionSeconds.toInt() else 0
        return "%02d:%02d".format(total / 60, total % 60)
    }
}
