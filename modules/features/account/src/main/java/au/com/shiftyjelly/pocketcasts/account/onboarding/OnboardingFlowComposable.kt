package au.com.shiftyjelly.pocketcasts.account.onboarding

import androidx.compose.runtime.Composable
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.rememberNavController
import au.com.shiftyjelly.pocketcasts.account.onboarding.import.OnboardingImportFlow.importFlowGraph
import au.com.shiftyjelly.pocketcasts.account.onboarding.recommendations.OnboardingRecommendationsFlow.onboardingRecommendationsFlowGraph
import au.com.shiftyjelly.pocketcasts.account.onboarding.upgrade.OnboardingFlowRoutes
import au.com.shiftyjelly.pocketcasts.account.onboarding.upgrade.OnboardingFlowRoutes.flowGraph
import au.com.shiftyjelly.pocketcasts.account.viewmodel.OnboardingUpgradeFeaturesState
import au.com.shiftyjelly.pocketcasts.account.viewmodel.OnboardingUpgradeFeaturesViewModel
import au.com.shiftyjelly.pocketcasts.compose.AppThemeWithBackground
import au.com.shiftyjelly.pocketcasts.compose.bars.SystemBarsStyles
import au.com.shiftyjelly.pocketcasts.models.type.SignInState
import au.com.shiftyjelly.pocketcasts.models.type.Subscription
import au.com.shiftyjelly.pocketcasts.preferences.voice.OnboardingLaunchGate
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
    /** True when the phone's language has voice support (VoiceLanguages). */
    voiceSupported: Boolean = true,
    /** Step 1's advance signal; null outside the intro flow. */
    launchGate: OnboardingLaunchGate? = null,
    introStepTracker: IntroStepTracker = hiltViewModel(),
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
            voiceSupported = voiceSupported,
            launchGate = launchGate,
            introStepTracker = introStepTracker,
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
                voiceSupported = voiceSupported,
                launchGate = launchGate,
                introStepTracker = introStepTracker,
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
    voiceSupported: Boolean,
    launchGate: OnboardingLaunchGate?,
    introStepTracker: IntroStepTracker,
) {
    fun onAccountCreated(rootDestination: String) {
        fun goToUpsell() {
            navController.navigate(OnboardingFlowRoutes.PlusUpgrade.routeWithSource(flow.source, forcePurchase = true)) {
                // clear backstack after account is created
                popUpTo(rootDestination) {
                    inclusive = true
                }
            }
        }

        when (flow) {
            is OnboardingFlow.ReferralLoginOrSignUp -> {
                exitOnboarding(OnboardingExitInfo.ShowReferralWelcome)
            }

            is OnboardingFlow.Upsell, is OnboardingFlow.UpsellSuggestedFolder -> {
                if (flow.source in forcedPurchaseSources) {
                    goToUpsell()
                } else {
                    exitOnboarding(OnboardingExitInfo.ShowPlusPromotion)
                }
            }

            is OnboardingFlow.DeviceApproval, is OnboardingFlow.EpisodeChatSignIn -> exitOnboarding(OnboardingExitInfo.Simple)

            // Step 6 sign-in in the intro flow → step 7: into the app (no upsell).
            is OnboardingFlow.InitialOnboarding -> exitOnboarding(OnboardingExitInfo.IntoApp)

            else -> exitOnboarding(OnboardingExitInfo.ShowPlusPromotion)
        }
    }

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

        onboardingRecommendationsFlowGraph(
            theme,
            flow = flow,
            onBackPress = {
                navController.popBackStack()
            },
            onComplete = {
                // Intro flow: recommendations are step 5, so completion lands on
                // step 6 (the sign-in page), persisted so a resume can reach it.
                // Other flows keep their sign-up path. The decision lives in
                // [recommendationsCompletionInfo] and is unit-tested there.
                val (stepToSave, destination) = recommendationsCompletionInfo(flow)
                stepToSave?.let(introStepTracker::save)
                navController.navigate(destination)
            },
            navController = navController,
            onUpdateSystemBars = onUpdateSystemBars,
        )

        flowGraph(
            theme = theme,
            flow = flow,
            navController = navController,
            onUpdateSystemBars = onUpdateSystemBars,
            signInState = signInState,
            featuresViewModel = featuresViewModel,
            state = state,
            onAccountCreated = { onAccountCreated(rootDestination) },
            exitOnboarding = exitOnboarding,
            finishOnboardingFlow = ::finishOnboardingFlow,
            onLoginToExistingAccount = { flow, subscription, exitInfo -> onLoginToExistingAccount(flow, subscription, exitInfo, navController) },
            voiceSupported = voiceSupported,
            launchGate = launchGate,
            introStepTracker = if (flow is OnboardingFlow.InitialOnboarding) introStepTracker else null,
        )
    }
}

/** Where the intro's step-5 (recommendations) completion goes, and which step
 *  to persist: the intro flow lands on step 6 (the sign-in page, saved so a
 *  resume reaches it); every other flow keeps its sign-up path. */
internal fun recommendationsCompletionInfo(flow: OnboardingFlow): Pair<IntroStep?, String> =
    if (flow is OnboardingFlow.InitialOnboarding) {
        IntroStep.Account to OnboardingFlowRoutes.LOG_IN_OR_SIGN_UP
    } else {
        null to OnboardingFlowRoutes.ROUTE_SIGN_UP
    }

private fun onLoginToExistingAccount(
    flow: OnboardingFlow,
    subscription: Subscription?,
    exitOnboarding: (OnboardingExitInfo) -> Unit,
    navController: NavHostController,
) {
    val directExit = loginToExistingAccountExitInfo(flow)
    if (directExit != null) {
        exitOnboarding(directExit)
        return
    }

    // Upgrade flows navigate to the upsell instead of exiting.
    when (flow) {
        is OnboardingFlow.PlusAccountUpgrade,
        is OnboardingFlow.PatronAccountUpgrade,
        is OnboardingFlow.PlusAccountUpgradeNeedsLogin,
        is OnboardingFlow.Upsell,
        is OnboardingFlow.UpsellSuggestedFolder,
        is OnboardingFlow.AccountUpgrade,
        -> {
            if (subscription == null) {
                navController.navigate(OnboardingFlowRoutes.PlusUpgrade.routeWithSource(source = flow.source, forcePurchase = true)) {
                    // clear backstack after successful login
                    popUpTo(OnboardingFlowRoutes.LOG_IN_OR_SIGN_UP) { inclusive = true }
                }
            } else {
                val exitInfo = if (flow is OnboardingFlow.UpsellSuggestedFolder) {
                    OnboardingExitInfo.ApplySuggestedFolders(flow.action)
                } else {
                    OnboardingExitInfo.Simple
                }
                exitOnboarding(exitInfo)
            }
        }

        // this should never happen, login is not initiated from welcome screen
        else -> Unit
    }
}

/** Where signing in to an EXISTING account leaves the onboarding. The intro flow
 *  goes into the app for step 7 (like the new-account and Not-now paths); the
 *  other direct flows keep their upsell or simple exits. Returns null for the
 *  upgrade flows, which navigate to the upsell instead of exiting. */
internal fun loginToExistingAccountExitInfo(flow: OnboardingFlow): OnboardingExitInfo? =
    when (flow) {
        is OnboardingFlow.AccountEncouragement,
        is OnboardingFlow.LoggedOut,
        is OnboardingFlow.EngageSdk,
        -> OnboardingExitInfo.ShowPlusPromotion

        // Step 6 sign-in in the intro flow → step 7: into the app (no upsell).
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
