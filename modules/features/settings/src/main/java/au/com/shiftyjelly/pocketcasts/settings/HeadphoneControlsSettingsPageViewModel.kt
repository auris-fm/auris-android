package au.com.shiftyjelly.pocketcasts.settings

import androidx.compose.ui.graphics.Color
import androidx.lifecycle.ViewModel
import au.com.shiftyjelly.pocketcasts.compose.plusGold
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.model.HeadphoneAction
import com.automattic.eventhorizon.EventHorizon
import com.automattic.eventhorizon.SettingsHeadphoneControlsBookmarkSoundToggledEvent
import com.automattic.eventhorizon.SettingsHeadphoneControlsNextChangedEvent
import com.automattic.eventhorizon.SettingsHeadphoneControlsPreviousChangedEvent
import com.automattic.eventhorizon.SettingsHeadphoneControlsShownEvent
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import timber.log.Timber

@HiltViewModel
class HeadphoneControlsSettingsPageViewModel @Inject constructor(
    private val eventHorizon: EventHorizon,
    private val settings: Settings,
) : ViewModel() {

    private val _state: MutableStateFlow<UiState> = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    // The entitlement grants bookmarks, so the add-bookmark action is always
    // available: no upsell, no locked icon.

    fun onShown() {
        eventHorizon.track(SettingsHeadphoneControlsShownEvent)
    }

    fun onConfirmationSoundChanged(playConfirmationSound: Boolean) {
        eventHorizon.track(
            SettingsHeadphoneControlsBookmarkSoundToggledEvent(
                enabled = playConfirmationSound,
            ),
        )
    }

    fun onNextActionSave(action: HeadphoneAction) {
        if (action.canSave()) {
            settings.headphoneControlsNextAction.set(action, updateModifiedAt = true)
            eventHorizon.track(
                SettingsHeadphoneControlsNextChangedEvent(
                    value = action.analyticsValue,
                ),
            )
        }
    }

    fun onPreviousActionSave(action: HeadphoneAction) {
        if (action.canSave()) {
            settings.headphoneControlsPreviousAction.set(action, updateModifiedAt = true)
            eventHorizon.track(
                SettingsHeadphoneControlsPreviousChangedEvent(
                    value = action.analyticsValue,
                ),
            )
        }
    }

    fun onOptionsDialogShown() = Unit

    private fun HeadphoneAction.canSave() = when (this) {
        HeadphoneAction.SKIP_BACK,
        HeadphoneAction.SKIP_FORWARD,
        -> true

        HeadphoneAction.ADD_BOOKMARK -> true

        HeadphoneAction.NEXT_CHAPTER,
        HeadphoneAction.PREVIOUS_CHAPTER,
        -> {
            Timber.e("Headphone action not supported")
            false
        }
    }

    data class UiState(
        val isAddBookmarkEnabled: Boolean = true,
        val addBookmarkIconId: Int? = null,
        val addBookmarkIconColor: Color = Color.plusGold,
    )
}
