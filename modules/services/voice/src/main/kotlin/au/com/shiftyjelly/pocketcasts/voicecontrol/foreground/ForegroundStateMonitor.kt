package au.com.shiftyjelly.pocketcasts.voicecontrol.foreground

import au.com.shiftyjelly.pocketcasts.coroutines.di.ApplicationScope
import au.com.shiftyjelly.pocketcasts.repositories.playback.AppLifecycleProvider
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@Singleton
class ForegroundStateMonitor @Inject constructor(
    private val appLifecycleProvider: AppLifecycleProvider,
    @ApplicationScope private val scope: CoroutineScope,
) {
    // NO GRACE CLOSE HERE (spec #28 round 2): the backgrounded close keys on the GATE's own
    // result — the service's ListeningMode.Off observer re-reads the combined gate and calls
    // onCaptureDisallowed() when the gate truly disallows. Closing grace from a separate
    // collector here raced the gate's own observation of the same foreground flow.
    val isInForeground: StateFlow<Boolean> = appLifecycleProvider.isInForeground
        .stateIn(scope, SharingStarted.Eagerly, false)
}
