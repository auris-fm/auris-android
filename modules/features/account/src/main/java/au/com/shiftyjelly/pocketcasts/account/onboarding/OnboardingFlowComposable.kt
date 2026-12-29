package au.com.shiftyjelly.pocketcasts.account.onboarding

import androidx.compose.runtime.Composable
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.rememberNavController
import au.com.shiftyjelly.pocketcasts.account.onboarding.import.OnboardingImportFlow.importFlowGraph
import au.com.shiftyjelly.pocketcasts.account.onboarding.upgrade.OnboardingFlowRoutes
import au.com.shiftyjelly.pocketcasts.account.onboarding.upgrade.OnboardingFlowRoutes.flowGraph
import au.com.shiftyjelly.pocketcasts.account.viewmodel.OnboardingUpgradeFeaturesState
import au.com.shiftyjelly.pocketcasts.account.viewmodel.OnboardingUpgradeFeaturesViewModel
import au.com.shiftyjelly.pocketcasts.compose.AppThemeWithBackground
import au.com.shiftyjelly.pocketcasts.compose.bars.SystemBarsStyles
import au.com.shiftyjelly.pocketcasts.models.type.SignInState
import au.com.shiftyjelly.pocketcasts.models.type.Subscription
import au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingExitInfo
import au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingFlow
import au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingUpgradeSource
import au.com.shiftyjelly.pocketcasts.ui.theme.Theme

@Composable
fun OnboardingFlowComposable(
    featuresViewModel: OnboardingUpgradeFeaturesViewModel,
    state: OnboardingUpgradeFeaturesState,
    theme: Theme.ThemeType,
    flow: OnboardingFlow,
    exitOnboarding: (OnboardingExitInfo) -> Unit,
    signInState: SignInState,
    onUpdateSystemBars: (SystemBarsStyles) -> Unit,
    navController: NavHostController = rememberNavController(),
) {
    if (flow is OnboardingFlow.PlusAccountUpgrade) {
        Content(
            featuresViewModel = @Suppress("ktlint:compose:vm-forwarding-check") featuresViewModel,
            state = state,
            theme = theme,
            flow = flow,
            exitOnboarding = exitOnboarding,
            signInState = signInState,
            navController = navController,
            onUpdateSystemBars = onUpdateSystemBars,
        )
    } else {
        AppThemeWithBackground(theme) {
            Content(
                featuresViewModel = @Suppress("ktlint:compose:vm-forwarding-check") featuresViewModel,
                state = state,
                theme = theme,
                flow = flow,
                exitOnboarding = exitOnboarding,
                signInState = signInState,
                navController = navController,
                onUpdateSystemBars = onUpdateSystemBars,
            )
        }
    }
}

@Composable
private fun Content(
    featuresViewModel: OnboardingUpgradeFeaturesViewModel,
    state: OnboardingUpgradeFeaturesState,
    theme: Theme.ThemeType,
    flow: OnboardingFlow,
    exitOnboarding: (OnboardingExitInfo) -> Unit,
    signInState: SignInState,
    navController: NavHostController,
    onUpdateSystemBars: (SystemBarsStyles) -> Unit,
) {
    fun finishOnboardingFlow() {
        val exitInfo = if (flow is OnboardingFlow.UpsellSuggestedFolder) {
            OnboardingExitInfo.ApplySuggestedFolders(flow.action)
        } else {
            OnboardingExitInfo.Simple
        }
        exitOnboarding(exitInfo)
    }

    val rootDestination = OnboardingFlowRoutes.startDestination(flow)

    NavHost(navController, rootDestination) {
        importFlowGraph(theme, navController, flow, onUpdateSystemBars)

        flowGraph(
            theme = theme,
            flow = flow,
            navController = navController,
            onUpdateSystemBars = onUpdateSystemBars,
            signInState = signInState,
            featuresViewModel = featuresViewModel,
            state = state,
            exitOnboarding = exitOnboarding,
            finishOnboardingFlow = ::finishOnboardingFlow,
        )
    }
}

/** Where signing in to an EXISTING account leaves the onboarding. The account step
 *  of first-run setup (`InitialOnboarding`) goes into the app (like the
 *  new-account path); the other direct flows keep their upsell or simple
 *  exits. Returns null for the upgrade flows, which navigate to the upsell
 *  instead of exiting. */
internal fun loginToExistingAccountExitInfo(flow: OnboardingFlow): OnboardingExitInfo? = when (flow) {
    is OnboardingFlow.AccountEncouragement,
    is OnboardingFlow.LoggedOut,
    is OnboardingFlow.EngageSdk,
    -> OnboardingExitInfo.ShowPlusPromotion

    // Sign-in on the account step of first-run setup → into the app (no upsell).
    is OnboardingFlow.InitialOnboarding -> OnboardingExitInfo.IntoApp

    is OnboardingFlow.ReferralLoginOrSignUp,
    is OnboardingFlow.DeviceApproval,
    is OnboardingFlow.EpisodeChatSignIn,
    -> OnboardingExitInfo.Simple

    else -> null
}

val forcedPurchaseSources = listOf(
    OnboardingUpgradeSource.BLOGS,
    OnboardingUpgradeSource.BOOKMARKS,
    OnboardingUpgradeSource.BOOKMARKS_SHELF_ACTION,
    OnboardingUpgradeSource.GENERATED_CHAPTERS,
    OnboardingUpgradeSource.GENERATED_TRANSCRIPTS,
    OnboardingUpgradeSource.SKIP_CHAPTERS,
    OnboardingUpgradeSource.SUGGESTED_FOLDERS,
    OnboardingUpgradeSource.THEMES,
    OnboardingUpgradeSource.UP_NEXT_SHUFFLE,
)
