package au.com.shiftyjelly.pocketcasts.preferences.voice

/**
 * The intro's step-1 advance signal. Step 1 (logo only) advances once the
 * model download has been scheduled and the first frame is drawn — a launch
 * screen, not something the user waits on. The voice module binds the
 * implementation; the onboarding flow suspends here.
 */
interface OnboardingLaunchGate {
    /** Suspends until the download's schedule attempt has finished. */
    suspend fun awaitScheduleAttempted()
}
