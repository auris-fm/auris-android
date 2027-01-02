package au.com.shiftyjelly.pocketcasts.repositories.sync

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * A held action happened: the cloud route refused a cloud-bound turn because the account still
 * owes a terms acceptance (docs/specs/accounts.md, After "Not now") — either the phone held it
 * before dialing or the server answered `terms_outdated`. The route knows no UI, so it emits
 * here. Only USER-STARTED actions signal: the voice gate, and the manual-sync gestures (pull
 * to refresh, the profile refresh button); background automatic sync stays silent, because the
 * spec ties the notice/notification to a held action the user tried. The app layer collects
 * [requests]: the foreground opens the updated-terms notice (through [TermsNoticeOpener], whose
 * pending flag the activity consumes), the background posts its one notification.
 */
class TermsHoldActionSignal {
    private val mutableRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    val requests: SharedFlow<Unit> = mutableRequests

    fun request() {
        mutableRequests.tryEmit(Unit)
    }
}

/**
 * The one door to the updated-terms notice: any caller — the app-lifetime hold handler on a
 * held action, the Settings row, the account screen — asks through [requestOpen], and the
 * foreground activity, collecting [pending] while STARTED, opens it through the same guarded
 * opener, so a second dialog never stacks on a showing one. The request PENDS as a flag, not
 * a flow event: "the process is visible" (the handler's foreground) is not "MainActivity is
 * STARTED" — another activity can be on top, or the collector not subscribed yet — and a
 * request made in that window must still open the notice once MainActivity can.
 */
@Singleton
class TermsNoticeOpener @Inject constructor() {
    private val mutablePending = MutableStateFlow(false)

    /** The unconsumed open request; only [requestOpen] and [consume] write it. */
    val pending: StateFlow<Boolean> = mutablePending

    fun requestOpen() {
        mutablePending.value = true
    }

    /** The activity consumed the request: it opened the notice, a dialog already shows, or
     *  the app is signed out and no notice may open over a signed-out app. */
    fun consume() {
        mutablePending.value = false
    }
}

/**
 * One updated-terms dialog at a time, process-wide: the foreground notice, a held action's
 * re-offer, the Settings row and the account screen all show through this guard, so none of
 * them stacks a second dialog onto a showing one.
 */
@Singleton
class TermsDialogGuard @Inject constructor() {
    private var showing = false

    fun canShow(): Boolean = !showing

    fun onShown() {
        showing = true
    }

    fun onDismissed() {
        showing = false
    }
}
