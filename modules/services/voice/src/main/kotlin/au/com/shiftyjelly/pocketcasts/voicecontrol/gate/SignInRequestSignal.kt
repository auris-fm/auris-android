package au.com.shiftyjelly.pocketcasts.voicecontrol.gate

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * A signed-out voice turn was refused: the cloud route asks for the sign-in sheet
 * (docs/specs/onboarding.md) without knowing any UI. The app layer collects [requests] and
 * opens the onboarding sign-in flow, the same way it collects the terms-outdated signal.
 */
class SignInRequestSignal {
    private val mutableRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    val requests: SharedFlow<Unit> = mutableRequests

    fun request() {
        mutableRequests.tryEmit(Unit)
    }
}
