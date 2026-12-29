package au.com.shiftyjelly.pocketcasts.profile

import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.compose.ui.platform.LocalContext
import au.com.shiftyjelly.pocketcasts.account.onboarding.OnboardingActivity
import au.com.shiftyjelly.pocketcasts.compose.AppTheme
import au.com.shiftyjelly.pocketcasts.compose.extensions.contentWithoutConsumedInsets
import au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingFlow
import au.com.shiftyjelly.pocketcasts.settings.onboarding.OnboardingUpgradeSource
import au.com.shiftyjelly.pocketcasts.views.fragments.BaseFragment
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class TrialFinishedFragment : BaseFragment() {

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ) = contentWithoutConsumedInsets {
        AppTheme(themeType = theme.activeTheme) {
            val context = LocalContext.current

            TrialFinishedPage(
                onUpgradeClick = {
                    activity?.onBackPressedDispatcher?.onBackPressed()
                    activity?.startActivity(
                        OnboardingActivity.newInstance(context, OnboardingFlow.Upsell(OnboardingUpgradeSource.UNKNOWN)),
                    )
                },
                onDoneClick = {
                    activity?.onBackPressedDispatcher?.onBackPressed()
                },
            )
        }
    }
}
