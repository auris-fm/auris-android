package au.com.shiftyjelly.pocketcasts.settings

import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.fragment.app.viewModels
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import au.com.shiftyjelly.pocketcasts.analytics.SourceView
import au.com.shiftyjelly.pocketcasts.compose.AppTheme
import au.com.shiftyjelly.pocketcasts.compose.extensions.contentWithoutConsumedInsets
import au.com.shiftyjelly.pocketcasts.models.type.SignInState
import au.com.shiftyjelly.pocketcasts.payment.SubscriptionTier
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.repositories.subscription.SubscriptionManager
import au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingFlow
import au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingLauncher
import au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingUpgradeSource
import au.com.shiftyjelly.pocketcasts.settings.viewmodel.SettingsAppearanceState
import au.com.shiftyjelly.pocketcasts.settings.viewmodel.SettingsAppearanceViewModel
import au.com.shiftyjelly.pocketcasts.ui.helper.FragmentHostListener
import au.com.shiftyjelly.pocketcasts.ui.theme.Theme
import au.com.shiftyjelly.pocketcasts.ui.worker.RefreshArtworkWorker
import au.com.shiftyjelly.pocketcasts.views.fragments.BaseFragment
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import au.com.shiftyjelly.pocketcasts.localization.R as LR

@AndroidEntryPoint
class AppearanceSettingsFragment :
    BaseFragment(),
    AppearanceListener {
    companion object {
        fun newInstance(): AppearanceSettingsFragment {
            return AppearanceSettingsFragment()
        }
    }

    @Inject lateinit var settings: Settings

    @Inject lateinit var subscriptionManager: SubscriptionManager

    private val viewModel: SettingsAppearanceViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        useSystemTheme = theme.getUseSystemTheme()
        isUpgradeClosed = settings.getUpgradeClosedAppearSettings()
    }
    private var useSystemTheme by mutableStateOf(false)
    private var isUpgradeClosed by mutableStateOf(false)
    private var themes by mutableStateOf(emptyList<Theme.ThemeType>())
    private var selectedTheme by mutableStateOf<Theme.ThemeType?>(null)
    private var signInState by mutableStateOf<SignInState?>(null)
    private var themeScrollRequest by mutableIntStateOf(0)

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?) = contentWithoutConsumedInsets {
        val bottomInsetPx by settings.bottomInset.collectAsStateWithLifecycle(0)
        val showArtworkOnLockScreen by viewModel.showArtworkOnLockScreen.collectAsStateWithLifecycle()
        val artworkConfiguration by viewModel.artworkConfiguration.collectAsStateWithLifecycle()
        val useDarkUpNext by settings.useDarkUpNextTheme.flow.collectAsStateWithLifecycle()
        val useDynamicColorsForWidget by settings.useDynamicColorsForWidget.flow.collectAsStateWithLifecycle()
        AppTheme(theme.activeTheme) {
            AppearanceSettingsPage(
                switches = AppearanceSwitches(
                    useSystemTheme = useSystemTheme,
                    showArtworkOnLockScreen = showArtworkOnLockScreen,
                    useEpisodeArtwork = artworkConfiguration.useEpisodeArtwork,
                    useDarkUpNext = useDarkUpNext,
                    useDynamicColorsForWidget = useDynamicColorsForWidget,
                ),
                showWidgetSection = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
                showUpgradeBanner = signInState?.isSignedInAsPlusOrPatron == false && !isUpgradeClosed,
                bottomInset = with(LocalDensity.current) { bottomInsetPx.toDp() },
                listener = this,
                themePicker = { ThemePicker() },
                toolbarModifier = Modifier.pointerInput(Unit) {
                    detectTapGestures(onLongPress = { theme.toggleDarkLightThemeActivity(requireActivity() as AppCompatActivity) })
                },
            )
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        viewModel.createAccountState.observe(viewLifecycleOwner) { state ->
            if (state is SettingsAppearanceState.ThemesAndIconsLoaded) {
                themes = state.themeList
                selectedTheme = state.currentThemeType
                scrollToCurrentTheme()
            }
        }

        viewModel.signInState.observe(viewLifecycleOwner) { signInState ->
            viewModel.changeThemeType.let { changeThemeType ->
                val beforeThemeType = changeThemeType.first
                val afterThemeType = changeThemeType.second

                if (beforeThemeType != null && afterThemeType != null) {
                    if (signInState.isSignedInAsPlusOrPatron) {
                        (activity as? AppCompatActivity)?.let {
                            theme.updateTheme(it, afterThemeType)
                            useSystemTheme = theme.getUseSystemTheme() // Update switch if changing the theme updated the setting
                            viewModel.updateChangeThemeType(Pair(null, null))
                        }
                    } else {
                        viewModel.updateChangeThemeType(Pair(null, null))
                        selectedTheme = beforeThemeType
                        scrollToCurrentTheme()
                    }
                }
            }

            this.signInState = signInState
        }

        viewModel.loadThemesAndIcons()
        viewModel.onShown()
    }

    override fun onNavigationClick() {
        requireActivity().onBackPressedDispatcher.onBackPressed()
    }

    override fun onUseSystemThemeChange(checked: Boolean) {
        useSystemTheme = checked
        viewModel.useAndroidLightDarkMode(checked, activity as? AppCompatActivity)
    }

    override fun onShowArtworkOnLockScreenChange(checked: Boolean) = viewModel.updateShowArtworkOnLockScreen(checked)

    override fun onUseEpisodeArtworkChange(checked: Boolean) = viewModel.updateUseEpisodeArtwork(checked)

    override fun onUseDarkUpNextChange(checked: Boolean) = viewModel.updateUpNextDarkTheme(checked)

    override fun onUseDynamicColorsForWidgetChange(checked: Boolean) = viewModel.updateWidgetForDynamicColors(checked)

    override fun onEpisodeArtworkConfigurationClick() = showEpisodeArtworkConfigurationFragment()

    override fun onRefreshArtworkClick() = refreshArtwork()

    override fun onUpgradeClick() = openOnboardingFlow()

    override fun onCloseUpgradeClick() {
        viewModel.onUpgradeBannerDismissed(SourceView.APPEARANCE)
        settings.setUpgradeClosedAppearSettings(true)
        isUpgradeClosed = true
    }

    private fun openOnboardingFlow(tier: SubscriptionTier? = null, source: OnboardingUpgradeSource = OnboardingUpgradeSource.APPEARANCE) {
        val onboardingFlow = tier?.takeIf { tier == SubscriptionTier.Patron }?.let {
            OnboardingFlow.Upsell(source = source)
        } ?: OnboardingFlow.Upsell(source)
        OnboardingLauncher.openOnboardingFlow(requireActivity(), onboardingFlow)
    }

    private fun scrollToCurrentTheme() {
        themeScrollRequest++
    }

    @Composable
    private fun ThemePicker() {
        val isPlusOrPatron = signInState?.isSignedInAsPlusOrPatron == true
        AppearancePicker(
            options = themes.map { themeType ->
                val isLocked = themeType.isPlus && !isPlusOrPatron
                val isSelected = themeType == selectedTheme
                AppearanceOption(
                    imageResId = themeType.iconResourceId,
                    label = stringResource(themeType.labelId),
                    imageContentDescription = stringResource(LR.string.settings_theme),
                    badgeResId = when {
                        isLocked -> R.drawable.ic_locked_plus
                        isSelected -> R.drawable.ic_circle_tick
                        else -> null
                    },
                    isSelected = isSelected,
                    isLocked = isLocked,
                )
            },
            isTall = true,
            endPadding = 8.dp,
            scrollRequest = themeScrollRequest,
            onClick = { index -> onThemeClick(themes[index]) },
        )
    }

    private fun onThemeClick(afterThemeType: Theme.ThemeType) {
        val beforeThemeType = selectedTheme ?: return
        val validTheme = !afterThemeType.isPlus || signInState?.isSignedInAsPlusOrPatron == true
        if (validTheme) {
            selectedTheme = afterThemeType
            (activity as? AppCompatActivity)?.let {
                theme.updateTheme(it, afterThemeType)
                useSystemTheme = theme.getUseSystemTheme() // Update switch if changing the theme updated the setting
                viewModel.onThemeChanged(afterThemeType)
            }
        } else {
            viewModel.updateChangeThemeType(Pair(beforeThemeType, afterThemeType))
            openOnboardingFlow(source = OnboardingUpgradeSource.THEMES)
            scrollToCurrentTheme()
        }
    }

    private fun showEpisodeArtworkConfigurationFragment() {
        (activity as? FragmentHostListener)?.addFragment(EpisodeArtworkConfigurationFragment())
    }

    private fun refreshArtwork() {
        viewModel.onRefreshArtwork()
        val activity = activity ?: return
        AlertDialog.Builder(activity)
            .setTitle(LR.string.settings_refresh_artwork_title)
            .setMessage(LR.string.settings_refresh_artwork_message)
            .setPositiveButton(LR.string.settings_refresh_artwork_ok, null)
            .show()
        RefreshArtworkWorker.start(activity)
    }
}
