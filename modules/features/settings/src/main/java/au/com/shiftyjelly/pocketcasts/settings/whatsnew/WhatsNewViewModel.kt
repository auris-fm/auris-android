package au.com.shiftyjelly.pocketcasts.settings.whatsnew

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import au.com.shiftyjelly.pocketcasts.payment.SubscriptionTier
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import au.com.shiftyjelly.pocketcasts.localization.R as LR

@HiltViewModel
class WhatsNewViewModel @Inject constructor() : ViewModel() {
    // The entitlement grants every Plus feature: the sheet is always shown
    // as an entitled user sees it, with no subscription read and no upsell.
    val state: StateFlow<UiState> = MutableStateFlow<UiState>(
        UiState.Loaded(feature = WhatsNewFeature.SyncedTranscripts(isUserEntitled = true)),
    )

    private val _navigationState: MutableSharedFlow<NavigationState> = MutableSharedFlow()
    val navigationState = _navigationState.asSharedFlow()

    fun onConfirm() {
        viewModelScope.launch {
            _navigationState.emit(NavigationState.ForceClose)
        }
    }

    sealed class UiState {
        data object Loading : UiState()

        data class Loaded(
            val feature: WhatsNewFeature,
        ) : UiState()
    }

    sealed interface WhatsNewFeature {
        @get:StringRes val title: Int

        @get:StringRes val message: Int

        @get:StringRes val confirmButtonTitle: Int

        @get:StringRes val closeButtonTitle: Int? get() = null

        @get:StringRes val confirmButtonNote: Int? get() = null
        val isUserEntitled: Boolean
        val subscriptionTier: SubscriptionTier? get() = null

        data class SyncedTranscripts(
            override val isUserEntitled: Boolean,
        ) : WhatsNewFeature {
            override val title = LR.string.synced_transcripts_whats_new_title
            override val message = LR.string.synced_transcripts_whats_new_message
            override val confirmButtonTitle
                get() = if (isUserEntitled) LR.string.got_it else LR.string.profile_start_free_trial
            override val confirmButtonNote = LR.string.synced_transcripts_whats_new_button_note
            override val subscriptionTier get() = SubscriptionTier.Plus
        }
    }

    sealed class NavigationState(
        open val shouldCloseOnConfirm: Boolean = true,
    ) {
        data object ForceClose : NavigationState()
    }
}
