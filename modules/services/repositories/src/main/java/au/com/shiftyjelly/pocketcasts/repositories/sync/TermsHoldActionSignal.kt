package au.com.shiftyjelly.pocketcasts.repositories.sync

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * A held action happened: the cloud route refused a cloud-bound turn because the account still
 * owes a terms acceptance (docs/specs/accounts.md, After "Not now") — either the phone held it
 * before dialing or the server answered `terms_outdated`. The route knows no UI, so it emits
 * here and the app layer collects [requests]: the foreground opens the updated-terms notice,
 * the background posts its one notification.
 */
class TermsHoldActionSignal {
    private val mutableRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    private val emitted = java.util.concurrent.atomic.AtomicInteger()

    val requests: SharedFlow<Unit> = mutableRequests

    /** How many held actions this signal has seen; tests observe it. */
    val requestCount: Int get() = emitted.get()

    fun request() {
        emitted.incrementAndGet()
        mutableRequests.tryEmit(Unit)
    }
}
