package au.com.shiftyjelly.pocketcasts.repositories.sync

import android.content.Context
import androidx.core.app.NotificationManagerCompat
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.preferences.TermsOfService
import au.com.shiftyjelly.pocketcasts.servers.sync.SyncServiceManager
import au.com.shiftyjelly.pocketcasts.servers.sync.auris.AurisAccount
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import retrofit2.HttpException

/** The write half of the gate: feed one session's terms answer. */
interface TermsSessionFeeding {
    fun updateFromSession(account: AurisAccount)
}

/** The read half of the gate: whether the signed-in account still owes a terms acceptance. */
interface TermsOutdatedReading {
    val outdated: StateFlow<Boolean>
}

/**
 * Whether the signed-in account still has to accept the current Terms
 * (docs/specs/accounts.md#accounts), and the one way it stops having to: the
 * updated-terms notice posting `POST /api/v1/account/terms`.
 *
 * The server answers `terms_current` on every session — sign-in, refresh and the acceptance
 * itself — so the gate is fed from all of them, and the latest answer wins: `false` only ever
 * comes from the server. The state persists, because the refusal to upload must survive an app
 * restart: until the notice's "Agree" lands, automatic uploads pause and signed-in Auris
 * requests are held.
 *
 * Signing out clears the state; a fresh sign-in is a new answer from the server.
 */
@Singleton
class TermsAcceptanceGate @Inject constructor(
    @ApplicationContext private val context: Context,
    private val syncAccountManager: SyncAccountManager,
    private val syncServiceManager: SyncServiceManager,
    private val syncManager: Lazy<SyncManager>,
    /** Lazy: the refresher feeds this gate, so the edge gate → refresher must not be eager. */
    private val sessionRefresher: Lazy<AurisSessionRefresher>,
) : TermsOutdatedReading,
    TermsSessionFeeding {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _outdated = MutableStateFlow(prefs.getBoolean(KEY_OUTDATED, false))

    /** True while the account has not accepted the server's current terms. */
    override val outdated: StateFlow<Boolean> = _outdated

    /**
     * Feed one session's account. `terms_current` absent (a server predating the rule) reads
     * as current: there is nothing to accept and nothing to hold.
     */
    override fun updateFromSession(account: AurisAccount) {
        setOutdated(account.termsCurrent == false)
    }

    /**
     * The server itself said the terms are outdated (a `403 terms_outdated` reached a caller
     * before a session did): the hold starts now, not at the next session answer.
     */
    fun markOutdated() {
        setOutdated(true)
    }

    /**
     * The notice's "Agree to updated Terms": post the version the notice showed, with the
     * session's bearer — through the one token path, `getCacheTokenOrLogin(accountRoute = true)`,
     * so an expired stored token is renewed on a 401 like every account route. The answer is
     * `200` with a fresh access token (no refresh token); the token the call carried is refused
     * until it expires, so the new token is adopted and the account (now current) feeds the gate.
     * The commit runs under the refresher's lock and only onto the account the call started
     * from: a sign-out or account switch mid-call drops the answer. `409 terms_outdated` means
     * the app's shown version is older than the server's — the hold stands and the caller tells
     * the user the app needs updating, because retrying cannot succeed.
     */
    suspend fun accept(version: String = TermsOfService.CURRENT_VERSION): TermsAcceptanceOutcome {
        val account = syncAccountManager.getAccount()
        val acceptance = try {
            syncManager.get().getCacheTokenOrLogin(accountRoute = true) { token ->
                syncServiceManager.aurisAcceptTerms(token, version)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpException) {
            // 409 terms_outdated: the app's shown version is older than the server's — only an
            // update fixes it, so the caller tells the user rather than retrying.
            return if (e.code() == 409) TermsAcceptanceOutcome.STALE else TermsAcceptanceOutcome.FAILED
        } catch (e: Exception) {
            // The service did not answer; the notice stays and the user can try again.
            return TermsAcceptanceOutcome.FAILED
        }
        val committed = sessionRefresher.get().commitAcceptedTerms(account, acceptance.accessToken)
        // Only the account the call started from is fed: a sign-out or switch mid-call dropped
        // the commit, and its answer must not land on whatever account is current now. A dropped
        // commit reads as a failure — the hold stands and the notice returns.
        if (!committed) return TermsAcceptanceOutcome.FAILED
        updateFromSession(acceptance.account)
        // The hold ended with an agreement: a later hold episode may post its notification
        // again — the once-cap describes one hold, not the app's lifetime.
        resetNotificationCap()
        return TermsAcceptanceOutcome.ACCEPTED
    }

    /** Signing out ends the account's terms state; the next sign-in is a new server answer. */
    fun clear() {
        setOutdated(false)
        // The hold ended with the account: a later hold episode may post its notification
        // again — the once-cap describes one hold, not the app's lifetime.
        resetNotificationCap()
    }

    private fun resetNotificationCap() {
        // The posted notification's text is "Open Auris to agree"; once agreed it must not
        // linger in the shade with a tap that does nothing any more.
        NotificationManagerCompat.from(context).cancel(Settings.NotificationId.TERMS_HOLD.value)
        TermsHoldNotificationPolicy(context.getSharedPreferences(TermsHoldNotificationPolicy.PREFS_NAME, Context.MODE_PRIVATE)).onNoticeOpened()
    }

    private fun setOutdated(value: Boolean) {
        prefs.edit().putBoolean(KEY_OUTDATED, value).apply()
        _outdated.value = value
    }

    private companion object {
        const val PREFS_NAME = "TermsAcceptance"
        const val KEY_OUTDATED = "terms_outdated"
    }
}

/** What posting the acceptance came to — the one mapping both notice callers switch on. */
enum class TermsAcceptanceOutcome {
    /** The acceptance landed: the new token is adopted, the gate reads current. */
    ACCEPTED,

    /** The app's shown version is older than the server's current one; retrying cannot succeed. */
    STALE,

    /** The service did not answer, or the commit was dropped; the hold stands, retry makes sense. */
    FAILED,
}

/** Signed-in requests held because the account still owes a terms acceptance. */
class TermsHoldException : IOException("held: the account has not accepted the current terms")
