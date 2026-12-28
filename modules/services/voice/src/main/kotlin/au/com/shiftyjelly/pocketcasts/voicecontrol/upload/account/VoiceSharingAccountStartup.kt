package au.com.shiftyjelly.pocketcasts.voicecontrol.upload.account

import android.accounts.AccountManager
import android.content.Context
import au.com.shiftyjelly.pocketcasts.repositories.sync.SyncAccountManager
import au.com.shiftyjelly.pocketcasts.servers.di.SyncServiceRetrofit
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.account.VoiceSharingMutationResult
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.enrollment.EnrollmentController
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The production STARTUP CONSUMER for the voice-sharing account boundary: reads the signed-in
 * account name from the ordinary sync account manager, builds the operations whose issuance,
 * pre-send, apply and 401 transitions are account-scoped, and observes external account changes
 * via AccountManager's accounts listener (async observation limit: detection happens when
 * observed, never claimed instant). Same app-start convention as VoiceSharingPolicyStartup.
 */
@Singleton
class VoiceSharingAccountStartup @Inject constructor(
    private val syncAccountManager: SyncAccountManager,
    @ApplicationContext private val context: Context,
    @SyncServiceRetrofit private val retrofit: Lazy<retrofit2.Retrofit>,
    /**
     * THE AURIS PROVIDER, injected as the AURIS-SCOPED interface rather than the routing
     * `CloudTokenProviding`. The account route verifies Auris tokens only, so this path either has
     * one or is refused; `AurisScopedTokenProviding` carries NO fallback branch by construction.
     */
    private val aurisToken: au.com.shiftyjelly.pocketcasts.repositories.cloud.AurisScopedTokenProviding,
    /** The durable saved choice; every accepted server answer mirrors into it. */
    private val savedSharingChoice: au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.SavedSharingChoiceStore,
    /**
     * Sign-out hooks live in the repositories module (voice cannot be its dependency), so this
     * startup registers the pending-off attempt there (the sign-out ordering rule).
     */
    hooks: au.com.shiftyjelly.pocketcasts.repositories.user.BeforeSignOutHooks,
) {

    /**
     * Bounded sign-out wait for the pending-off attempt, widened by tests to the wedge guard
     * (a constructor parameter would break the @Inject graph: Dagger cannot provide a Long).
     */
    @androidx.annotation.VisibleForTesting
    internal var signOutResendWaitMs: Long = DEFAULT_SIGN_OUT_RESEND_WAIT_MS

    init {
        hooks.register { sendPendingOffBeforeSignOut() }
    }

    val state = VoiceSharingAccountState()

    /** Post-commit hook target: the collection authority registers itself here when composed. */
    @Volatile
    var enrollmentEvidenceListener: ((VoiceSharingAccountProjection?, String?) -> Unit)? = null

    /** Session-end observer: evidence must die with the session even before a new one starts. */
    @Volatile
    var sessionEndedListener: (() -> Unit)? = null

    /** Wake slot for the uploader: fired when the signed-in account changes or disappears. */
    @Volatile
    var authorityMovedListener: (() -> Unit)? = null

    /** The signed-in account's name, or null. The durable choice is per-account. */
    fun currentAccountName(): String? = syncAccountManager.getEmail()

    /**
     * Voice-side account-change token for the Settings/Enrollment fence. It increments whenever the
     * signed-in account name changes, so a tap issued under one account never applies to another.
     */
    private val sessionGenerationCounter = AtomicLong(0)

    fun ownerSessionGeneration(): Long = sessionGenerationCounter.get()

    /** Last observed account name, so an account change is reported exactly once. */
    @Volatile
    private var lastSeenAccount: String? = null

    init {
        // State fence is the single commit point for every projection change (GET/enrollment/
        // withdrawal/401/session-end): post-commit mirror notification ONLY — no authority is
        // derived here; CollectionAuthority re-reads state + account name at each decision.
        state.onProjectionListener = { projection ->
            enrollmentEvidenceListener?.invoke(projection, currentAccountName())
        }
    }

    val operations: VoiceSharingAccountOperations by lazy {
        VoiceSharingAccountOperations(
            api = VoiceSharingAccountApi.create(retrofit.get()),
            state = state,
            currentAccountName = ::currentAccountName,
            currentSession = ::ownerSessionGeneration,
            aurisToken = aurisToken, // the bearer SOURCE (Auris-issued only, no fallback branch)
            // A 401 here revokes only the AURIS credential (force a re-mint from the same account).
            // The upstream session is left alone -- clearing it would sign the user out of the
            // account that minted the token, which is a worse failure than the one we fixed.
            onCredentialInvalid = {},
            onAurisCredentialRefused = { aurisToken.refreshToken() },
            savedSharingChoice = savedSharingChoice,
        )
    }

    /**
     * The account-scoped durable WITHDRAWN writer, shared by the controller's withdrawal and the
     * settings ViewModel's tap-time admission close: ONE path, ONE record, no second flag.
     *
     * The withdrawal TAP also writes the durable WITHDRAWN record BEFORE the server answer: the
     * saved WITHDRAWN record IS the local stop, and it must be in place while the request is in
     * flight or if it fails, so the next capture never admits under a stale ENROLLED record.
     *
     * SYNCHRONOUS COMMIT COST: the record commits on the caller's frame, before `withdraw()` even
     * issues its request. That is the point — the stop exists at tap time — and the write is one
     * small prefs commit; it never awaits the network and cannot be deferred behind the request.
     */
    fun localWithdrawalWriter(): (account: String?) -> Boolean = { tappedAccount ->
        // The durable write runs under the publication lock, the same scope a refresh answer's
        // check+persist takes: the stop binds to the account that received the tap and cannot
        // interleave with a refresh republishing enrollment.
        state.underPublicationLock {
            // A stale tap (the account changed under it) writes NOTHING: only the tapped account's
            // own record is ever stopped, and never the replacement account's.
            if (tappedAccount.isNullOrBlank() || currentAccountName() != tappedAccount) {
                false
            } else {
                // THE OFF STILL TO BE SENT (the Voice Sharing spec): the durable stop is written BEFORE the
                // request, with the pending marker, so a failed request leaves an off the app
                // resends until the server answers with its new state (200 with a parseable body).
                savedSharingChoice.recordPendingOff(tappedAccount)
            }
        }
    }

    /**
     * The enrollment UI's seam (plan Task 2 + UI shell). Built here because every piece it drives —
     * the operations, the state fence, the local purge — is owned by this startup.
     *
     * [clearLocalPending] is wired to the QUEUE's own revocation transaction rather than a bare file
     * sweep, so "stop everything now" uses the same ownership-locked path as every other revocation.
     * The caller supplies it because the store belongs to the upload composition; when nothing has
     * composed the queue yet, the no-op is correct — there is no pending work to stop.
     */
    fun enrollmentController(clearLocalPending: () -> Unit): EnrollmentController = EnrollmentController(
        enrollOperation = { acceptedDisclosureVersion, applyUnderGuard ->
            operations.enroll(acceptedDisclosureVersion, applyUnderGuard)
        },
        withdrawOperation = { applyUnderGuard, admittedAccount, admittedSession ->
            // The epoch is captured from the fresh projection inside the account transaction. The
            // admission's account AND session ride through: a stale tap is refused at issue and at
            // apply.
            operations.withdraw(applyUnderGuard, admittedAccount, admittedSession)
        },
        clearLocalPending = clearLocalPending,
        // A later on is refused while this account's off is unanswered (the Voice Sharing spec).
        pendingOffExists = { account -> account != null && savedSharingChoice.hasPendingOff(account) },
        recordLocalWithdrawal = localWithdrawalWriter(),
        liveAccount = ::currentAccountName,
        // Results are fenced to the account they were issued under, so an account switch
        // mid-flight cannot apply one account's outcome to another's screen.
        ownerSession = { ownerSessionGeneration() },
    )

    /** Called once from the application's onCreate; idempotent. */
    fun initializeOnAppStart() {
        // INSTALLED-PATH DIAGNOSTIC (staging): one line per projection refresh tells us whether
        // the authenticated membership GET applied or was refused. Notifications only.
        state.onRefreshObserved = { diagnostic ->
            timber.log.Timber.i(
                "voice-sharing projection refresh: kind=%s status=%s bodyBytes=%s requestIds=%s detail=%s",
                diagnostic.kind,
                diagnostic.status,
                diagnostic.bodyBytes,
                diagnostic.requestIds.joinToString(",") { it.ifBlank { "-" } },
                diagnostic.detail,
            )
        }
        // The account may ALREADY be readable when the app starts (normal cold start): announce it
        // once here so any readiness observer gets the same trigger a later transition would give.
        lastSeenAccount = currentAccountName()
        val initial = lastSeenAccount
        if (initial != null) {
            refreshOrdinaryChoiceIfUnsaved(initial)
            // An off the server never confirmed (restart, network failure) is resent (the Voice Sharing spec).
            resendPendingOffIfDue(initial)
        }
        AccountManager.get(context).addOnAccountsUpdatedListener({
            val after = currentAccountName()
            if (after != lastSeenAccount) {
                if (after == null) {
                    // NO send here (the sign-out ordering rule): by the time this listener fires the account's
                    // refresh token is already gone, so the Auris bearer can never be minted. The
                    // attempt lives in the app's own sign-out action (`sendPendingOffBeforeSignOut`),
                    // while the token still exists; a removal from system settings simply waits for
                    // that account's next sign-in, which the spec allows.
                    finishSessionEndOnce()
                } else {
                    sessionEndOnce.set(false)
                    lastSeenAccount = after
                    sessionGenerationCounter.incrementAndGet()
                    // The old session's projection must not survive into the next account: the row
                    // reads this projection, so it dies with the session .
                    state.clear()
                    sessionEndedListener?.invoke()
                }
            }
            authorityMovedListener?.invoke()
            // Same acquisition on a REAL account transition to the new identity (guard is per account).
            after?.let {
                refreshOrdinaryChoiceIfUnsaved(it)
                resendPendingOffIfDue(it)
            }
        }, null, false)
    }

    /** Reconciles external account state and fires session-end loss to subscribers. */
    fun reconcileAndNotifySessionEnd() {
        val after = currentAccountName()
        if (after != lastSeenAccount) {
            if (after == null) {
                // Same as the listener above: no send — the credential is already gone.
                finishSessionEndOnce()
                authorityMovedListener?.invoke()
                return
            }
            sessionEndOnce.set(false)
            lastSeenAccount = after
            sessionGenerationCounter.incrementAndGet()
            state.clear() // session-end projection dies here; see the account listener above
            sessionEndedListener?.invoke()
        }
        after?.let { refreshOrdinaryChoiceIfUnsaved(it) }
    }

    /**
     * The app's own sign-out action calls this BEFORE it removes the account (the sign-out ordering rule):
     * one bounded attempt at the pending off, under the credential that is still valid. Blocking
     * is fine here because it runs on the sign-out coroutine (`SyncManager.signOut`), never on the
     * main looper — the OS listener's path does no send at all.
     *
     * Returns true when the off was confirmed (the flag is then already cleared).
     */
    suspend fun sendPendingOffBeforeSignOut(): Boolean {
        val account = currentAccountName() ?: return false
        if (!savedSharingChoice.hasPendingOff(account)) return false
        val work = resendPendingOffIfDue(account) ?: return false
        val completed = withTimeoutOrNull(signOutResendWaitMs) { work.join() }
        if (completed == null) return false
        return !savedSharingChoice.hasPendingOff(account)
    }

    private val sessionEndOnce = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Runs the session-end effects exactly once per session (listener and reconcile both call it). */
    private fun finishSessionEndOnce() {
        if (sessionEndOnce.compareAndSet(false, true)) {
            lastSeenAccount = null
            sessionGenerationCounter.incrementAndGet()
            state.clear()
            sessionEndedListener?.invoke()
        }
    }

    /**
     * ONE ordinary account refresh per process per account, ONLY while that account has no saved
     * sharing choice/provenance. The refresh is the EXISTING ordinary GET (`refreshProjection`):
     * the server's real answer is applied through the existing account-transaction funnel, which is
     * what mirrors the saved choice. Nothing is fabricated: a refused/failed fetch leaves the saved
     * state absent (fail-closed collection refuses), and the next process launch may try again —
     * once, not on a loop. No poller, no session-readiness or cache-freshness gate; off choices,
     * local stops and account fences are untouched (this only ACQUIRES, never admits).
     */
    private val refreshAttemptedAccounts = java.util.Collections.synchronizedSet(HashSet<String>())
    private val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Resends this account's pending off until its `PUT` is answered `2xx` (the Voice Sharing
     * spec).
     * 335). Called on app start and on every account transition, so the off survives restarts;
     * a failed attempt leaves the flag in place for the next wake. The flag is cleared by the
     * withdrawal's own confirmed effects (the saved-choice write), never here.
     */
    private fun resendPendingOffIfDue(account: String?): kotlinx.coroutines.Job? {
        if (account == null) return null
        if (!savedSharingChoice.hasPendingOff(account)) return null
        // ONE in-flight resend per account (the one-in-flight-resend rule): putIfAbsent returning null means WE
        // inserted, so WE own the send; a non-null marker means someone else is sending and we
        // return nothing. The marker is removed in the job's finally, so it covers the running
        // send, not just the launch.
        if (resendsInFlight.putIfAbsent(account, pendingMarker) != null) return null
        // BOUND TO ITS ACCOUNT (the account-binding rule): the request is issued for this identity or refused, so
        // a switch that lands before it runs can never withdraw someone else's membership.
        val sessionAtLaunch = sessionGenerationCounter.get()
        return resendScope.launch {
            try {
                val result = operations.resendOff(
                    account = account,
                    admittedSession = sessionAtLaunch,
                    applyUnderGuard = { effect -> state.underPublicationLock { effect() } },
                )
                timber.log.Timber.i(
                    "voice-sharing pending-off resend: account=%s confirmed=%s",
                    account.hashCode(),
                    result is VoiceSharingMutationResult.OffApplied,
                )
            } finally {
                resendsInFlight.remove(account)
            }
        }
    }

    private val resendsInFlight = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private val pendingMarker = Any()

    private val resendScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private companion object {
        /** Bounded sign-out wait for the pending-off attempt (bounded to a few seconds). */
        const val DEFAULT_SIGN_OUT_RESEND_WAIT_MS = 4_000L
    }

    private fun refreshOrdinaryChoiceIfUnsaved(account: String) {
        if (savedSharingChoice.read(account) != null) return // a saved known choice never needs a fetch
        if (!refreshAttemptedAccounts.add(account)) return // once per process per account; no loop
        refreshScope.launch {
            val fetched = operations.refreshProjection()
            timber.log.Timber.i("voice-sharing startup acquisition: account-refreshed=%s applied=%s", account.hashCode(), fetched)
        }
    }
}
