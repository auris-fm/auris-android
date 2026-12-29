package au.com.shiftyjelly.pocketcasts.account.onboarding.upgrade

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import au.com.shiftyjelly.pocketcasts.account.onboarding.setup.SetupEmailSignIn
import au.com.shiftyjelly.pocketcasts.account.onboarding.setup.SetupRoot
import au.com.shiftyjelly.pocketcasts.account.viewmodel.OnboardingUpgradeFeaturesState
import au.com.shiftyjelly.pocketcasts.account.viewmodel.OnboardingUpgradeFeaturesViewModel
import au.com.shiftyjelly.pocketcasts.compose.AppTheme
import au.com.shiftyjelly.pocketcasts.compose.bars.SystemBarsStyles
import au.com.shiftyjelly.pocketcasts.compose.theme
import au.com.shiftyjelly.pocketcasts.models.type.SignInState
import au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingExitInfo
import au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingFlow
import au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingUpgradeSource
import au.com.shiftyjelly.pocketcasts.ui.theme.Theme
import au.com.shiftyjelly.pocketcasts.utils.extensions.requireBoolean
import au.com.shiftyjelly.pocketcasts.utils.extensions.requireSerializable

object OnboardingFlowRoutes {
    const val CREATE_FREE_ACCOUNT = "create_free_account"
    const val ENCOURAGE_FREE_ACCOUNT = "encourage_free_account"
    const val FORGOT_PASSWORD = "forgot_password"
    const val LOG_IN = "log_in"
    const val LOG_IN_OR_SIGN_UP = "log_in_or_sign_up"
    const val ROUTE_INTRO_CAROUSEL = "new_intro_carousel"

    /** First-run setup: the opening, then the four setup steps. */
    const val ROUTE_SETUP = "setup"
    const val ROUTE_LOG_IN = "new_log_in"
    const val ROUTE_SIGN_UP = "new_sign_up"

    object PlusUpgrade {
        private const val ROUTE_BASE = "plus_upgrade"

        const val SOURCE_ARGUMENT_KEY = "source"
        const val FORCE_PURCHASE_ARGUMENT_KEY = "force_purchase"

        // The route variable should only be used to navigate to the PlusUpgrade screens
        // when they are the startDestination and the args for these startDestinations are set using default values.
        // They are parsed based on this deep-link-like route by the navigation component.
        // For more details check here: https://developer.android.com/jetpack/compose/navigation#nav-with-args
        // In all other cases, use the routeWithSource function.
        const val ROUTE = "$ROUTE_BASE/{$SOURCE_ARGUMENT_KEY}?$FORCE_PURCHASE_ARGUMENT_KEY={$FORCE_PURCHASE_ARGUMENT_KEY}"

        fun routeWithSource(
            source: OnboardingUpgradeSource,
            forcePurchase: Boolean = false,
        ) = "$ROUTE_BASE/$source?$FORCE_PURCHASE_ARGUMENT_KEY=$forcePurchase"
    }

    fun startDestination(flow: OnboardingFlow) = when (flow) {
        is OnboardingFlow.InitialOnboarding -> ROUTE_SETUP

        // Password screens are gone: every signed-out entry lands on the emailed-code sign-in.
        is OnboardingFlow.Welcome,
        is OnboardingFlow.PlusAccountUpgradeNeedsLogin,
        is OnboardingFlow.EngageSdk,
        is OnboardingFlow.ReferralLoginOrSignUp,
        is OnboardingFlow.AccountEncouragement,
        is OnboardingFlow.LoggedOut,
        is OnboardingFlow.DeviceApproval,
        is OnboardingFlow.EpisodeChatSignIn,
        -> ROUTE_SIGN_UP

        // Cannot use OnboardingNavRoute.PlusUpgrade.routeWithSource here, it is set as a defaultValue in the PlusUpgrade composable,
        // see https://stackoverflow.com/a/70410872/1910286
        is OnboardingFlow.PlusAccountUpgrade,
        is OnboardingFlow.PatronAccountUpgrade,
        is OnboardingFlow.Upsell,
        is OnboardingFlow.UpsellSuggestedFolder,
        is OnboardingFlow.AccountUpgrade,
        -> PlusUpgrade.ROUTE
    }

    fun NavGraphBuilder.flowGraph(
        theme: Theme.ThemeType,
        flow: OnboardingFlow,
        navController: NavController,
        featuresViewModel: OnboardingUpgradeFeaturesViewModel,
        state: OnboardingUpgradeFeaturesState,
        signInState: SignInState,
        onUpdateSystemBars: (SystemBarsStyles) -> Unit,
        finishOnboardingFlow: () -> Unit,
        exitOnboarding: (OnboardingExitInfo) -> Unit,
    ) {
        composable(ROUTE_SETUP) {
            // The last setup step hands off to the player: the player opens
            // after setup ends (the account step itself lands with the
            // Auris sign-in work).
            SetupRoot(
                onTail = { exitOnboarding(OnboardingExitInfo.IntoApp) },
            )
        }

        composable(ROUTE_SIGN_UP) {
            // The password screens are gone: this route is the emailed-code
            // sign-in, reached both from setup and from any signed-out entry.
            SetupEmailSignIn(
                onSignedIn = finishOnboardingFlow,
                onBack = {
                    val hasPopped = navController.popBackStack()
                    if (!hasPopped) {
                        finishOnboardingFlow()
                    }
                },
            )
        }

        composable(
            route = PlusUpgrade.ROUTE,
            arguments = listOf(
                navArgument(PlusUpgrade.SOURCE_ARGUMENT_KEY) {
                    type = NavType.EnumType(OnboardingUpgradeSource::class.java)
                    /* Set default value for onboarding flows with startDestination. */
                    when (flow) {
                        is OnboardingFlow.PatronAccountUpgrade,
                        is OnboardingFlow.PlusAccountUpgrade,
                        is OnboardingFlow.Upsell,
                        is OnboardingFlow.UpsellSuggestedFolder,
                        is OnboardingFlow.AccountUpgrade,
                        -> {
                            defaultValue = flow.source
                        }

                        // Not a startDestination, default value should not be set.
                        is OnboardingFlow.AccountEncouragement,
                        is OnboardingFlow.EngageSdk,
                        is OnboardingFlow.DeviceApproval,
                        is OnboardingFlow.EpisodeChatSignIn,
                        is OnboardingFlow.InitialOnboarding,
                        is OnboardingFlow.LoggedOut,
                        is OnboardingFlow.PlusAccountUpgradeNeedsLogin,
                        is OnboardingFlow.ReferralLoginOrSignUp,
                        is OnboardingFlow.Welcome,
                        -> Unit
                    }
                },
                navArgument(PlusUpgrade.FORCE_PURCHASE_ARGUMENT_KEY) {
                    type = NavType.BoolType
                    defaultValue = false
                },
            ),
        ) { navBackStackEntry ->
            val arguments = requireNotNull(navBackStackEntry.arguments)
            val upgradeSource = arguments.requireSerializable<OnboardingUpgradeSource>(PlusUpgrade.SOURCE_ARGUMENT_KEY)
            val forcePurchase = arguments.requireBoolean(PlusUpgrade.FORCE_PURCHASE_ARGUMENT_KEY)

            val userCreatedNewAccount = when (upgradeSource) {
                OnboardingUpgradeSource.ACCOUNT_DETAILS,
                OnboardingUpgradeSource.APPEARANCE,
                OnboardingUpgradeSource.ICONS,
                OnboardingUpgradeSource.THEMES,
                OnboardingUpgradeSource.BANNER_AD,
                OnboardingUpgradeSource.BLOGS,
                OnboardingUpgradeSource.BOOKMARKS,
                OnboardingUpgradeSource.BOOKMARKS_SHELF_ACTION,
                OnboardingUpgradeSource.END_OF_YEAR,
                OnboardingUpgradeSource.FILES,
                OnboardingUpgradeSource.FOLDERS,
                OnboardingUpgradeSource.SUGGESTED_FOLDERS,
                OnboardingUpgradeSource.FOLDERS_PODCAST_SCREEN,
                OnboardingUpgradeSource.HEADPHONE_CONTROLS_SETTINGS,
                OnboardingUpgradeSource.LOGIN,
                OnboardingUpgradeSource.LOGIN_PLUS_PROMOTION,
                OnboardingUpgradeSource.OVERFLOW_MENU,
                OnboardingUpgradeSource.PLUS_DETAILS,
                OnboardingUpgradeSource.PROFILE,
                OnboardingUpgradeSource.SKIP_CHAPTERS,
                OnboardingUpgradeSource.SETTINGS,
                OnboardingUpgradeSource.SLUMBER_STUDIOS,
                OnboardingUpgradeSource.UP_NEXT_SHUFFLE,
                OnboardingUpgradeSource.GENERATED_CHAPTERS,
                OnboardingUpgradeSource.GENERATED_TRANSCRIPTS,
                OnboardingUpgradeSource.EPISODE_CHAT,
                OnboardingUpgradeSource.DEEP_LINK,
                OnboardingUpgradeSource.FINISHED_ONBOARDING,
                OnboardingUpgradeSource.SYNCED_TRANSCRIPTS,
                OnboardingUpgradeSource.WHATS_NEW,
                OnboardingUpgradeSource.UNKNOWN,
                -> false

                OnboardingUpgradeSource.RECOMMENDATIONS -> true
            }

            OnboardingUpgradeFlow(
                viewModel = @Suppress("ktlint:compose:vm-forwarding-check") featuresViewModel,
                state = state,
                flow = flow,
                source = upgradeSource,
                isLoggedIn = signInState.isSignedIn,
                forcePurchase = forcePurchase,
                onBackPress = {
                    if (userCreatedNewAccount) {
                        navController.popBackStack()
                    } else {
                        exitOnboarding(OnboardingExitInfo.Simple)
                    }
                },
                onNeedLogin = { navController.navigate(ROUTE_SIGN_UP) },
                onProceed = { finishOnboardingFlow() },
                onUpdateSystemBars = onUpdateSystemBars,
            )
        }
    }
}
