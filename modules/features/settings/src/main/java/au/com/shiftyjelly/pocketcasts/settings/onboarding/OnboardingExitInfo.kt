package au.com.shiftyjelly.pocketcasts.settings.onboarding

sealed interface OnboardingExitInfo {
    data object Simple : OnboardingExitInfo

    /** The intro flow's step 7: into the app, with the chosen episode ready to play. */
    data object IntoApp : OnboardingExitInfo

    data object ShowPlusPromotion : OnboardingExitInfo

    data object ShowReferralWelcome : OnboardingExitInfo

    data class ApplySuggestedFolders(
        val action: SuggestedFoldersAction,
    ) : OnboardingExitInfo
}
