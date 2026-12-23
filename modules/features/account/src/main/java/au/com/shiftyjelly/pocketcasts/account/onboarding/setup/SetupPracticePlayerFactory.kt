package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

/** Makes the practice step's player: the bundled clip on a real device. */
fun interface SetupPracticePlayerFactory {
    fun create(): SetupPracticePlayer
}
