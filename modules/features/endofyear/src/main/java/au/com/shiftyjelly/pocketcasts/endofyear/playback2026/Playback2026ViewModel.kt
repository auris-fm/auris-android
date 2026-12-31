package au.com.shiftyjelly.pocketcasts.endofyear.playback2026

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import au.com.shiftyjelly.pocketcasts.repositories.endofyear.EndOfYearManager
import com.automattic.pocketcasts.playback.PlaybackPayload
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber

@HiltViewModel
class Playback2026ViewModel @Inject constructor(
    private val endOfYearManager: EndOfYearManager,
) : ViewModel() {
    private val _payload = MutableStateFlow<PlaybackPayload?>(null)

    /** The payload to show, or null while the listening history is synced and read. */
    val payload: StateFlow<PlaybackPayload?> = _payload.asStateFlow()

    init {
        viewModelScope.launch {
            val archetype = async { fetchArchetype() }
            // Listening history sync is Pocket Casts' server: hard off in code,
            // whatever the flags say, so the local history is used.
            Timber.i("Playback 2026: listening history not synced, using local data")
            _payload.value = endOfYearManager.getPlaybackStats(Playback2026.YEAR).toPlaybackPayload(Playback2026.YEAR, archetype.await())
        }
    }

    /**
     * The listener archetype the server works out. Hard off in code, so the
     * stories always show their default.
     */
    private suspend fun fetchArchetype(): PlaybackPayload.Archetype? {
        // The archetype is worked out by Pocket Casts' server: hard off in code,
        // whatever the flags say.
        return null
    }
}
