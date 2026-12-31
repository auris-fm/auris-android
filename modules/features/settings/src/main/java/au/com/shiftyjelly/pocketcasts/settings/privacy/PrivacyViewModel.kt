package au.com.shiftyjelly.pocketcasts.settings.privacy

import androidx.lifecycle.ViewModel
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

@HiltViewModel
class PrivacyViewModel @Inject constructor(
    private val settings: Settings,
    private val userAnalyticsSettings: UserAnalyticsSettings,
) : ViewModel() {

    var isFragmentChangingConfigurations: Boolean = false
    sealed class UiState {
        data class Loaded(
            val analytics: Boolean,
            val listeningStats: Boolean,
            val crashReports: Boolean,
        ) : UiState()
    }

    private val mutableUiState = MutableStateFlow<UiState>(
        UiState.Loaded(
            analytics = settings.collectAnalytics.value,
            listeningStats = settings.collectListeningStats.value,
            crashReports = settings.sendCrashReports.value,
        ),
    )
    val uiState: StateFlow<UiState> = mutableUiState.asStateFlow()

    fun updateAnalyticsSetting(on: Boolean) {
        userAnalyticsSettings.updateAnalyticsSetting(on)
        mutableUiState.value = (mutableUiState.value as UiState.Loaded).copy(analytics = on)
    }

    fun updateListeningStatsSetting(on: Boolean) {
        settings.collectListeningStats.set(on, updateModifiedAt = true)
        mutableUiState.value = (mutableUiState.value as UiState.Loaded).copy(listeningStats = on)
    }

    fun updateCrashReportsSetting(on: Boolean) {
        userAnalyticsSettings.updateCrashReportsSetting(on)
        mutableUiState.value = (mutableUiState.value as UiState.Loaded).copy(crashReports = on)
    }
}
