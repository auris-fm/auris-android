package au.com.shiftyjelly.pocketcasts.ui

import android.content.Context
import android.content.Intent
import au.com.shiftyjelly.pocketcasts.repositories.sync.EXTRA_OPEN_TERMS_NOTICE
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsAcceptanceGate
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsHoldActionSignal
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsHoldNotification
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsNoticeOpener
import au.com.shiftyjelly.pocketcasts.voicecontrol.foreground.ForegroundStateMonitor
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The app-lifetime decision for a held action (docs/specs/accounts.md, After "Not now"):
 * collects [TermsHoldActionSignal.requests] for as long as the process lives — not inside an
 * activity, which is stopped exactly when the background branch matters — and either opens the
 * notice in the foreground (through [TermsNoticeOpener], so MainActivity's guarded opener
 * shows it) or posts the hold's one notification.
 */
@Singleton
class TermsHoldActionHandler @Inject constructor(
    private val signal: TermsHoldActionSignal,
    private val termsAcceptanceGate: TermsAcceptanceGate,
    private val foregroundStateMonitor: ForegroundStateMonitor,
    private val termsHoldNotification: TermsHoldNotification,
    private val termsNoticeOpener: TermsNoticeOpener,
    @ApplicationContext private val context: Context,
) {
    /** Called once from the Application, on the application scope. */
    fun start(scope: CoroutineScope) {
        scope.launch {
            signal.requests.collect {
                // The gate is the hold's own state: a stale signal (for example one emitted
                // just before an agreement committed) must not re-offer anything.
                if (termsAcceptanceGate.outdated.value) {
                    if (foregroundStateMonitor.isInForeground.value) {
                        termsNoticeOpener.requestOpen()
                    } else {
                        termsHoldNotification.show(openNoticeIntent())
                    }
                }
            }
        }
    }

    /**
     * The tap's destination. A real action, so the notification relay's
     * [android.content.Intent] copy keeps it and re-launches MainActivity with
     * [EXTRA_OPEN_TERMS_NOTICE] cold and warm.
     */
    internal fun openNoticeIntent() = Intent(context, MainActivity::class.java).apply {
        action = ACTION_OPEN_TERMS_NOTICE
        putExtra(EXTRA_OPEN_TERMS_NOTICE, true)
    }

    companion object {
        const val ACTION_OPEN_TERMS_NOTICE = "au.com.shiftyjelly.pocketcasts.action.OPEN_TERMS_NOTICE"
    }
}
