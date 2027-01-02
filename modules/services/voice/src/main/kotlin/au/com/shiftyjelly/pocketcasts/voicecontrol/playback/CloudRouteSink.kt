package au.com.shiftyjelly.pocketcasts.voicecontrol.playback

import au.com.shiftyjelly.pocketcasts.crashlogging.feedback.FeedbackSendResult
import au.com.shiftyjelly.pocketcasts.crashlogging.feedback.FeedbackSender
import au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudPendingConfirmation
import au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudPendingOperation
import au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteContext
import au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteErrorCodes
import au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteEvent
import au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteHint
import au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudRouteTurn
import au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTokenProviding
import au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnRoute
import au.com.shiftyjelly.pocketcasts.repositories.fingerprint.CloudConfig
import au.com.shiftyjelly.pocketcasts.repositories.fingerprint.FingerprintTimingManager
import au.com.shiftyjelly.pocketcasts.repositories.sync.SyncManager
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsAcceptanceGate
import au.com.shiftyjelly.pocketcasts.repositories.sync.TermsHoldActionSignal
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer
import au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.VoiceLifecycleDiagnostics.Event
import au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.VoiceLifecycleDiagnostics.Kind
import au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.VoiceLifecycleDiagnostics.Reason
import au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.VoiceLifecycleDiagnostics.Source
import au.com.shiftyjelly.pocketcasts.voicecontrol.dialog.PendingConfirmation
import au.com.shiftyjelly.pocketcasts.voicecontrol.dialog.PendingConfirmationStore
import au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.EarconId
import au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.ResolvedSpokenLine
import au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.SpokenTemplateResolver
import au.com.shiftyjelly.pocketcasts.voicecontrol.foreground.ForegroundStateMonitor
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.SignInRequestSignal
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.PlaybackContext
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceResponse
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.VoiceLifecycleDiagnostics as Trace

@Singleton
class CloudRouteSink internal constructor(
    private val resolveBaseUrl: () -> String,
    private val tokenProvider: CloudTokenProviding,
    /**
     * Whether a signed-in account backs this turn (docs/specs/onboarding.md): a signed-out
     * question is refused client-side with the sign-in line and the sign-in sheet, and is
     * never sent. Read at the turn's entry, like iOS reads its account gate.
     */
    private val isSignedIn: () -> Boolean = { true },
    /** Invoked when a signed-out turn is refused: presents the sign-in sheet. */
    private val onSignInRequired: () -> Unit = {},
    private val playbackSink: VoicePlaybackSink,
    private val fingerprintTimingManager: FingerprintTimingManager,
    private val playbackContextProvider: PlaybackContextProvider,
    private val conversationAdmission: CloudConversationAdmission = CloudConversationAdmission(),
    private val cloudPlaybackContextState: CloudPlaybackContextState,
    private val analytics: CloudRouteAnalytics,
    private val templateResolver: SpokenTemplateResolver = SpokenTemplateResolver(emptyMap()),
    private val currentLocale: () -> Locale = { Locale.getDefault() },
    /**
     * Whether the app is playing audio right now. The turn pauses the player to
     * hold the user's place, and restoring that pause is only legitimate if
     * there was playback to pause: claiming a pause that never happened resumes
     * a player the user had deliberately stopped.
     */
    private val isHostPlaying: () -> Boolean,
    /**
     * How many play/pause/stop commands the playback layer has seen. Sampled
     * *after* the turn takes its own pause, so the value expected at restore
     * accounts for that pause; any further command — a user's tap or their voice
     * — means someone else now owns the player's state and the turn must not
     * restore over them.
     */
    private val playbackCommandRevision: () -> Long = { 0L },
    /**
     * The current episode's duration in seconds, for resolving a NEGATIVE absolute position as an
     * offset back from the episode end. Zero when no episode is loaded, which makes such a seek
     * resolve to the beginning rather than to a position the episode does not have.
     */
    private val episodeDurationSeconds: () -> Int = { 0 },
    /**
     * The player's LIVE position in milliseconds, or null when it cannot be read. A correction
     * measures at the playhead, not at the position the estimate asked for: playback has moved on
     * by the time the mapping converges, and the reference heard there is what the target is
     * compared against. A poll that cannot read it is skipped rather than measured at the seek
     * point, which would compare the target against a position playback has already left.
     */
    private val currentPlaybackPositionMs: suspend () -> Int?,
    /**
     * Monotonic elapsed ms (`SystemClock.elapsedRealtime` in production), injected so the session
     * cap can be driven without real waiting. The cap measures a DURATION, so it must not ride the
     * wall clock: a network time sync between the seek and the convergence would end the correction
     * early or stretch it far past the cap. Boot-time on purpose: the seek-correction session cap
     * and the pause-release stamps measure real elapsed time and MUST keep running across deep
     * sleep — a correction session that should have expired at the cap must not come back to life
     * after a wake and seek on stale context.
     */
    private val elapsedNowMs: () -> Long,
    /**
     * The render clock for the interrupt-settlement tail gate, in the CLOCK_MONOTONIC domain —
     * `SystemClock.uptimeMillis` in production, the SAME domain the capture side stamps the
     * per-speech onset in (the Oboe getTimestamp observation and the fallback are both
     * CLOCK_MONOTONIC). `elapsedRealtime` would offset the comparison by all suspend time since
     * boot — on a device that has slept, hours — making every stamp read "earlier" than the
     * render, so genuine speech after an error would be discarded silently. Used ONLY for
     * [InterruptSettlement.failureAtMs]; the session-cap readers above keep boot time.
     */
    private val onsetClockNowMs: () -> Long,
    /**
     * Whether a privacy event has closed the window, so restoring the turn's pause would resume
     * playback the user's own privacy action ended. A privacy closure does not go through the
     * playback layer, so it does not advance the command revision and must be consulted separately.
     */
    private val isPrivacyClosed: () -> Boolean = { false },
    /** Monotonic privacy-closure count; a change across the turn means privacy ended it. */
    private val privacyClosureCount: () -> Long = { 0L },
    /** Audio player for cloud-delivered binary audio frames. */
    private val audioPlayer: CloudAudioPlayer? = null,
    private val gracePeriodSignal: GracePeriodSignal? = null,
    /** Test seam: inject a transport factory to bypass WebSocket in unit tests. */
    private val transportFactory: ((String, okhttp3.OkHttpClient, au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransportObserver?) -> au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransport)? = null,
    /** Test seam: a custom OkHttp client for the route socket (MockWebServer wiring). */
    private val okHttpClient: okhttp3.OkHttpClient? = null,
    /**
     * Holds connections opened early, before the turn existed. Null disables adoption: every turn
     * dials for itself.
     */
    private val earlyConnectionOpener: au.com.shiftyjelly.pocketcasts.repositories.cloud.EarlyConnectionOpener? = null,
    /**
     * Called when the cloud route refuses a turn with terms_outdated: the account has not
     * accepted the current terms (docs/specs/accounts.md#accounts). The sink starts the hold and
     * raises the updated-terms notice from here, so the refusal both ends this turn and starts
     * the acceptance flow.
     */
    private val onTermsOutdated: (() -> Unit)? = null,
    /**
     * Whether the signed-in account still owes a terms acceptance (docs/specs/accounts.md,
     * After "Not now"). Read at the turn's entry, like the signed-out gate: the app already
     * knows the hold, so a cloud-bound turn is refused on the phone without waiting for a
     * server answer — no request is sent.
     */
    private val isTermsOutdated: () -> Boolean = { false },
    /** Whether the app is in the foreground while the turn runs; it picks the terms line. */
    private val isAppInForeground: () -> Boolean = { true },
    /**
     * The held action happened: the phone refused a cloud-bound turn (or the server answered
     * `terms_outdated`). The app raises the updated-terms notice — opens it in the foreground,
     * posts its one background notification otherwise (docs/specs/accounts.md, After "Not now").
     */
    private val onTermsHoldEncountered: () -> Unit = {},
    /**
     * Emits on every user-initiated seek or skip outside the voice path, so a pending seek
     * correction stands down instead of yanking playback out of the user's hand.
     */
    private val userSeeks: Flow<Unit> = emptyFlow(),
    /**
     * Where pending seek corrections run. The correction outlives the turn that requested it —
     * matching may converge seconds later — so it cannot run as a child of the turn. Injected so a
     * caller owns that lifetime; production gets the application-lifetime scope.
     */
    @au.com.shiftyjelly.pocketcasts.coroutines.di.ApplicationScope
    private val seekCorrectionScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    /**
     * The app's live app-owned confirmation (voice-intents.md > Multi-Turn and Confirmation). The
     * sink begins one when a cloud `action` names an operation that requires confirmation, carries
     * it on every turn while it lives, and executes it only on a matching `pending_resolution`.
     */
    private val pendingConfirmations: PendingConfirmationStore = PendingConfirmationStore(),
    /**
     * The crash-reporting SDK's feedback sender, the SAME path the form uses (feedback-and-error-triage.md,
     * What the apps send): a confirmed voice feedback goes through here with `source: voice_feedback`.
     * Null when the graph did not provide one (unit tests without Hilt): a confirmed send then fails
     * with the failed line rather than crashing.
     */
    private val feedbackSender: (() -> FeedbackSender?)? = null,
) : VoiceCloudRouteSink,
    CloudAnswerBargeIn {

    init {
        // FIRST AUDIBLE is observed here because this is where the turn's identity lives: the player
        // only knows that sound started, and the timing table needs to know FOR WHICH TURN.
        // The stage is the PRESENTATION instant — the first AudioTimestamp with framePosition > 0,
        // in the track's monotonic nanoTime base (the timing clock's own base) — not the
        // submission-side stamp, which can be seconds early on an underrun. The audible listener
        // stays for the ducking/gate consumers; it no longer speaks for this stage.
        audioPlayer?.addFirstWriteListener { returnedNanos ->
            activeTimingRequestId.get()?.let { id ->
                au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.markFor(id, au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.Stage.FirstWriteReturned, returnedNanos)
            }
        }
        audioPlayer?.addFirstAudibleListener { presentationNanos ->
            activeTimingRequestId.get()?.let { id ->
                au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.markFor(
                    id,
                    au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.Stage.FirstAudible,
                    presentationNanos,
                )
            }
        }
    }

    @Inject constructor(
        cloudConfig: CloudConfig,
        tokenProvider: CloudTokenProviding,
        playbackSink: VoicePlaybackSink,
        fingerprintTimingManager: FingerprintTimingManager,
        playbackContextProvider: PlaybackContextProvider,
        cloudPlaybackContextState: CloudPlaybackContextState,
        analytics: CloudRouteAnalytics,
        templateResolver: SpokenTemplateResolver,
        currentLocale: () -> Locale,
        playbackContextMonitor: PlaybackContextMonitor,
        audioPlayer: CloudAudioPlayer?,
        gracePeriodSignal: GracePeriodSignal,
        @au.com.shiftyjelly.pocketcasts.coroutines.di.ApplicationScope
        seekCorrectionScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        earlyConnectionOpener: au.com.shiftyjelly.pocketcasts.repositories.cloud.EarlyConnectionOpener? = null,
        // Production wiring for [onTermsOutdated]: the gate is reached lazily, so the sink never
        // forces the gate's graph edge on construction and tests construct without Hilt. The
        // callback is derived here, not injected as a lambda — Dagger cannot provide one.
        termsAcceptanceGate: dagger.Lazy<TermsAcceptanceGate>? = null,
        // Production wiring for [isAppInForeground]: the terms hold line follows the app's
        // visibility (docs/specs/accounts.md, After "Not now"); optional like the other lazy
        // seams so tests construct without Hilt.
        foregroundStateMonitor: ForegroundStateMonitor? = null,
        // Production wiring for [isSignedIn] and [onSignInRequired], same lazy pattern as the
        // terms gate: tests construct without Hilt; Dagger cannot provide a lambda.
        syncManager: dagger.Lazy<SyncManager>? = null,
        signInRequestSignal: dagger.Lazy<SignInRequestSignal>? = null,
        // Production wiring for the app-owned confirmation (pending_confirmation / pending_resolution)
        // and the voice feedback send path: the same FeedbackSender the form uses.
        pendingConfirmations: PendingConfirmationStore = PendingConfirmationStore(),
        feedbackSender: dagger.Lazy<FeedbackSender>? = null,
        // Production wiring for [onTermsHoldEncountered], same lazy pattern.
        termsHoldActionSignal: dagger.Lazy<TermsHoldActionSignal>? = null,
    ) : this(
        resolveBaseUrl = cloudConfig::baseUrl,
        tokenProvider = tokenProvider,
        playbackSink = playbackSink,
        fingerprintTimingManager = fingerprintTimingManager,
        playbackContextProvider = playbackContextProvider,
        cloudPlaybackContextState = cloudPlaybackContextState,
        analytics = analytics,
        audioPlayer = audioPlayer,
        gracePeriodSignal = gracePeriodSignal,
        templateResolver = templateResolver,
        currentLocale = currentLocale,
        pendingConfirmations = pendingConfirmations,
        feedbackSender = feedbackSender?.let { lazy -> { lazy.get() } },
        isHostPlaying = { playbackContextMonitor.isHostAudioActive.value },
        playbackCommandRevision = playbackContextMonitor::playbackCommandRevision,
        episodeDurationSeconds = playbackContextMonitor::episodeDurationSeconds,
        currentPlaybackPositionMs = playbackContextMonitor::currentPlaybackPositionMs,
        isPrivacyClosed = playbackContextMonitor::isPrivacyClosed,
        elapsedNowMs = { android.os.SystemClock.elapsedRealtime() },
        onsetClockNowMs = { android.os.SystemClock.uptimeMillis() },
        // Only closures that coincided with the host's audio stopping carry a playback fact. A
        // visibility-only closure must not strand a turn-owned pause: the hold policy releases a
        // turn's own pause when the answer completes, unless playback actually stopped or a user
        // command superseded it.
        privacyClosureCount = playbackContextMonitor::playbackStopClosureCount,
        userSeeks = playbackContextMonitor.userSeeks,
        seekCorrectionScope = seekCorrectionScope,
        earlyConnectionOpener = earlyConnectionOpener,
        onTermsOutdated = termsAcceptanceGate?.let { lazy -> { lazy.get().markOutdated() } },
        isTermsOutdated = { termsAcceptanceGate?.get()?.outdated?.value ?: false },
        isAppInForeground = { foregroundStateMonitor?.isInForeground?.value ?: true },
        onTermsHoldEncountered = { termsHoldActionSignal?.get()?.request() },
        isSignedIn = { syncManager?.get()?.isLoggedIn() ?: true },
        onSignInRequired = { signInRequestSignal?.get()?.request() },
    )

    /**
     * Turn ownership and player-state transitions, serialized by one mutex.
     *
     * A monitor lock is not enough: the restore *suspends* (resume loads the
     * play queue), so checking ownership and then restoring outside the lock
     * lets a newer turn register and pause during that suspension — the older
     * turn then resumes the shared player under the newer turn.
     */
    private val turnMutex = Mutex()

    // Volatile so a pending correction's watcher, running on its own scope, reads the CURRENT turn
    // rather than a stale value from another thread's write.
    @Volatile
    private var activeTurnId: Long = 0

    /** The correction loop of the last uncovered reference seek; superseded by a newer seek. */
    private val pendingSeekCorrection = AtomicReference<Job?>(null)

    // --- BARGE-IN STATE (cloud-assistant.md > Interruption) ---

    /**
     * The request id whose answer is (or was last) audible, set when the player starts playing
     * this turn's audio and cleared whenever that audio is stopped — by a server interrupt, a
     * successor's transfer, or the user's own speech. Null means nothing is credited as audible.
     */
    @Volatile
    private var playingRequestId: String? = null

    /** The conversation [playingRequestId] belongs to; kept together with it. */
    @Volatile
    private var playingConversationId: String? = null

    /**
     * The turn whose answer the user's speech stopped WHILE its socket was still live: its
     * remaining audio frames must not restart the player. Cleared at every turn registration.
     */
    @Volatile
    private var bargeInStoppedRequestId: String? = null

    /**
     * The transport carrying the current turn, so a speech onset can send the interrupt frame on
     * its live socket (path 1). Cleared when the exchange completes — after that the fact can
     * only travel as a pending report (path 2).
     */
    private val activeTransport = AtomicReference<au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransport?>(null)

    // This turn's OWN transport, keyed by request id: a terminal must clear only the transport it
    // belongs to, never whatever happens to be current when it runs — a successor may have
    // registered its live socket in between, and clearing that would send its onsets down the
    // pending-report path while a perfectly good socket exists.
    private val transportByRequestId = java.util.concurrent.ConcurrentHashMap<String, au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransport>()

    /**
     * The answer interrupted after its socket had closed, keyed by conversation, waiting to ride
     * the next cloud turn's authentication frame. ONE report per conversation — the server accepts
     * one object, and the most recent interruption is the one that matters for the transcript.
     * Dropped with the conversation: a turn in a new conversation takes nothing the abandoned one
     * left behind.
     */
    private val pendingInterrupts = java.util.concurrent.ConcurrentHashMap<String, au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnFrame.InterruptReport>()

    // An interruption reported on a LIVE socket whose turn has not seen its terminal yet: a
    // successor cloud turn must wait for that terminal before it registers and cancels the
    // interrupted turn — cancelling closes the socket before the server's acknowledgement, and
    // the conversation would lose the settlement the contract requires. Completed when the
    // interrupted turn's exchange ends; cleared by the first turn that waits on it.

    /**
     * WHO reported the one failure an interrupt may produce (ONE FAILURE PER INTERRUPT, final
     * rule in core PR 308). Recorded atomically with the settlement's outcome under
     * [turnMutex], so the interrupted turn's own error line and the discarded successor's
     * error earcon can never BOTH sound, in either arrival order:
     *  - [NONE] nobody has reported: the next gate discard reports with the error earcon.
     *  - [REFUSED] the interrupt was refused; the discard's earcon is the report.
     *  - [BY_SUCCESSOR] the terminal handed the report to the successor waiting at the gate:
     *    the terminal's own line stays silent, the successor's earcon is the failure.
     *  - [BY_TERMINAL] the interrupted turn rendered its own error (no successor was waiting,
     *    or the code is not `internal_error`): the gate discard is silent — but a speech
     *    started AFTER the failure rendered ([InterruptSettlement.failureAtMs]) is fresh and
     *    submits.
     */
    private enum class FailureClaim { NONE, REFUSED, BY_SUCCESSOR, BY_TERMINAL }

    private class InterruptSettlement(val requestId: String) {
        val outcome = kotlinx.coroutines.CompletableDeferred<SettlementOutcome>()

        @Volatile var successorWaiting: Boolean = false

        @Volatile var failureClaim: FailureClaim = FailureClaim.NONE

        /** The failure's render time on the onset clock (onsetClockNowMs); the gate compares a follow-up's speech onset against it. */
        @Volatile var failureAtMs: Long = Long.MIN_VALUE
    }

    private var interruptSettlement: InterruptSettlement? = null

    /** The failure a turn recorded, by request id; the next terminal for the SAME id stays silent. */
    private var lastFailureClaim: kotlin.Pair<String, FailureClaim>? = null

    /**
     * How the interrupted turn's exchange ended. The terminal `done` — interrupted OR a racing
     * completed one — is the settlement acknowledgement and releases a waiting successor to
     * dispatch. An `error` terminal or a lost transport is NOT: the follow-up is discarded with
     * a local generic failure (the contract never dispatches an unacknowledged successor), and
     * the pending correction is dropped only for the `error` case, whose exchange was never
     * recorded — a lost transport keeps it.
     */
    private enum class SettlementOutcome { SETTLED, FAILED }

    /**
     * The request id whose timing table the FIRST AUDIBLE mark belongs to, set while this sink is
     * actively serving that turn and cleared when the turn ends. The audible fact itself comes from
     * the player, one consumer among several, so it arrives through the listener list.
     */
    // Atomic so an old turn's clear cannot erase a successor's id written between the
    // comparison and the store (a plain @Volatile check-and-set is not atomic).
    private val activeTimingRequestId = java.util.concurrent.atomic.AtomicReference<String?>(null)
    private var activeTurn: Job? = null

    /**
     * True while this turn still *owes* the player the restore of a pause it
     * applied — an obligation, not a description of the player's state. The
     * two part company on purpose: after a `pause` action the player is paused
     * while this is `false` (the user asked for that pause, so it is not ours
     * to undo), and while a turn plays it is `false` too.
     *
     * Ownership-scoped rather than per-turn: when a turn is superseded the
     * successor inherits the paused player, so the obligation has to transfer
     * with ownership — otherwise a successor that fails between registration
     * and its own pause leaves audio paused with no owner (a handoff gap, not
     * just a race).
     */
    // Volatile: the pending correction's loop reads it from its own seekCorrectionScope, on
    // another dispatcher than the turn that sets it.
    @Volatile
    private var playerAutoPaused = false

    /**
     * Wall-clock ms at which this sink gave the player back, stamped just before
     * [playerAutoPaused] clears. The seek correction's wall cap anchors here -- at the later of
     * this action's seek and this stamp -- so an answer longer than the cap does not end the
     * session before its audio resumes. Null until the first release.
     */
    @Volatile
    private var pauseReleasedAtMs: Long? = null

    /**
     * The episode the hold paused, recorded AT the hold (voice-intents.md, "A barge-in takes over the hold": a change to another episode
     * during the hold ends the hold as a no-op). The release resumes only this episode -- a bare
     * resume could start a recording the user selected while the answer played. Null when the
     * turn carried no episode, which releases as an episode-independent resume.
     */
    @Volatile
    private var heldEpisodeId: String? = null

    /** ONE field for the whole handover lifecycle (voice-intents.md, "A barge-in takes over the
     *  hold"), guarded by [turnMutex]: WAITING after the barge-in, CLAIMED when a dispatch has
     *  taken it at its entry (the retained capture id travels with it), OWNED once the turn
     *  registered after the claim -- only THAT turn's exits release or adopt it. */
    private sealed interface HandoverState {
        /** WAITING CARRIES THE ONSET CAPTURE'S OWN ID: the hold is this capture's, so an
         *  old session's late release naming a different capture cannot free it. */
        data class Waiting(val captureId: java.util.UUID?) : HandoverState
        data class Claimed(val captureId: java.util.UUID?) : HandoverState
        data class Owned(val turnId: Long) : HandoverState
    }

    private var handover: HandoverState? = null

    /** A server `pause` action over an open hold: the release is the server's, not ours -- the
     *  turn's end must not resume, and the cap clock stays stopped until playback can run. */
    private var serverPausedOverHold = false

    /** The command revision in force when this turn chain took the pause. */
    private var pauseCommandRevision: Long = 0L

    /**
     * The privacy-closure count taken when the turn committed to its hold. Latched per hold, not
     * per turn: a later wake clears the flag before the owning turn's cleanup runs, and the
     * handed-over hold inherits this latch rather than re-sampling past what happened since.
     */
    private var privacyClosuresAtPause: Long? = null
    private val turnCounter = AtomicLong(0)

    override suspend fun routeToCloud(
        request: String,
        context: PlaybackContext,
        isLiveGraceTurn: Boolean,
        capturedOrigin: Long?,
        isWakeOriginated: Boolean,
        admitted: String?,
        speechStartedAtMs: Long?,
    ): CloudTurnResult = routeTurn(
        request = request,
        context = context,
        isLiveGraceTurn = isLiveGraceTurn,
        capturedOrigin = capturedOrigin,
        isWakeOriginated = isWakeOriginated,
        hint = null,
        admittedId = admitted,
        speechStartedAtMs = speechStartedAtMs,
        // Read HERE, at the entry point: a caller that builds a turn through this route must not
        // silently get English because it did not know about the field.
        uiLanguage = uiLanguageForWire(),
    )

    override suspend fun routeToCloudWithHint(
        request: String,
        context: PlaybackContext,
        hint: CloudRouteHint,
        isLiveGraceTurn: Boolean,
        capturedOrigin: Long?,
        isWakeOriginated: Boolean,
        admitted: String?,
        speechStartedAtMs: Long?,
    ): CloudTurnResult = routeTurn(
        request = request,
        context = context,
        isLiveGraceTurn = isLiveGraceTurn,
        capturedOrigin = capturedOrigin,
        isWakeOriginated = isWakeOriginated,
        hint = hint,
        admittedId = admitted,
        speechStartedAtMs = speechStartedAtMs,
        uiLanguage = uiLanguageForWire(),
    )

    /**
     * Prepares a turn ONCE, for a controller that may dispatch it more than once.
     *
     * The returned turn carries its REQUEST IDENTITY fixed: a RETRY reuses it unchanged -- it must not
     * re-prepare, because re-preparing would mint a second conversation and consume the wake selection a
     * second time, so a retried request would look like a new user act.
     *
     * The CONVERSATION PAIR is provisional until the turn is sent. A first dispatch re-decides it against
     * what the worker has acknowledged by then, since the predecessor's handshake can arrive between this
     * prepare and that dispatch. A retry keeps the pair it was prepared with.
     *
     * Returns null when the origin has been superseded: nothing is sent, so no conversation is created
     * on behalf of a turn that has already been replaced.
     */
    override suspend fun prepareTurn(
        request: String,
        context: PlaybackContext,
        isLiveGraceTurn: Boolean,
        capturedOrigin: Long?,
        isWakeOriginated: Boolean,
        hint: CloudRouteHint?,
        /** The logical request this turn belongs to, when the caller is preparing a retry. */
        logicalRequestId: String?,
        /** True when the caller is RETRYING, so a lookup miss is a refusal rather than a first attempt. */
        isRetry: Boolean,
        sourceLanguage: String?,
        /** PER-SPEECH IDENTITY of the utterance, carried from the engine onto the built turn. */
        speechStartedAtMs: Long?,
        /** The dispatching capture: the engine capture this turn belongs to, carried on every
         *  engine dispatch; a handover adoption matches it against the claimed hold's capture.
         *  Null when the dispatch came from outside the engine's pipeline (a controller retry, a
         *  dialog caller). */
        captureId: java.util.UUID?,
    ): CloudRouteTurn? {
        return conversationAdmission.retainOrPrepare(
            logicalRequestId,
            isRetry,
            continuesGraceWindow = isLiveGraceTurn,
            wakeOriginated = isWakeOriginated,
        ) {
            // THE ADMITTED UTTERANCE IDENTITY IS THE WIRE IDENTITY (spec 3b1def9/f47e972): minted once
            // at admission, carried unchanged onto the wire. A dispatch without one is a caller bug --
            // refusing here means no wire request exists that client logs cannot name. Never mint here.
            val admitted = logicalRequestId?.takeIf { it.isNotBlank() } ?: run {
                Timber.w("cloud turn refused: no admitted request identity (chars=%d)", request.length)
                return@retainOrPrepare null
            }
            val origin = capturedOrigin ?: conversationAdmission.currentOriginForTest()
            val admission = conversationAdmission.prepare(
                origin = origin,
                isLiveGraceTurn = isLiveGraceTurn,
                isWakeOriginated = isWakeOriginated,
            ) ?: return@retainOrPrepare null
            CloudRouteTurn(
                request = request,
                sourceLanguage = sourceLanguage,
                // READ ONCE, AT PREPARE. RETENTION is what keeps a retry's language: a retry reuses
                // the retained turn (which already holds this value) rather than reaching here, in
                // the same way it keeps the conversation handle. So a locale switched between the
                // two dispatches cannot make one request answer in two languages.
                uiLanguage = uiLanguageForWire(),
                context = buildRouteContext(context),
                requestId = admitted,
                // No structured-results surface is rendered client-side, so no
                // result capability is advertised.
                capabilities = emptyList(),
                routeHint = hint,
                conversationId = admission.conversationId,
                conversationMode = admission.mode,
                capturedOrigin = origin,
                speechStartedAtMs = speechStartedAtMs,
                captureId = captureId,
                // READ ONCE, AT PREPARE, like the language: the turn carries the confirmation the
                // app held when it was prepared, and a retry resends the same turn.
                pendingConfirmation = pendingConfirmationForWire(),
            )
        }
    }

    /**
     * Dispatches an ALREADY PREPARED turn, through the SAME lifecycle a first dispatch takes.
     *
     * NOT a shortcut to the transport. A retry must re-validate its origin before touching transport or
     * shared state, and must still register, hold the turn's place and clean up like any other turn --
     * a raw transport call would send an invalidated turn and skip the ownership bookkeeping the rest
     * of the engine depends on.
     *
     * Returns the response the normal path would, including the refusal when the retry's origin has
     * been invalidated in the meantime.
     */
    override fun retainedTurnFor(logicalRequestId: String): CloudRouteTurn? = conversationAdmission.retained(logicalRequestId)

    /** Retires the turns belonging to [endedGeneration], reporting the identities retired. */
    override fun endWindow(endedGeneration: Long): List<String> = conversationAdmission.endWindow(endedGeneration)

    /**
     * Forgets [logicalRequestId]'s retained turn: no retry of it is coming.
     *
     * The production binding for the dialog's abandonment callback. Without a binding, a prepared turn
     * is held for the life of the process, and a later dispatch naming a finished request would be
     * admitted as a retry of work that is done.
     */
    override fun forgetRetained(logicalRequestId: String) {
        conversationAdmission.forgetRetained(logicalRequestId)
    }

    override suspend fun dispatchPrepared(prepared: CloudRouteTurn, isRetry: Boolean): CloudTurnResult = dispatchPreparedReporting(prepared, isRetry, null)

    /**
     * The first-attempt entry that also carries the AUXILIARY outcome channel: the hold pause is a
     * real observation, reported distinctly so the caller still records its own action as unobserved.
     */
    override suspend fun dispatchPreparedReporting(
        prepared: CloudRouteTurn,
        isRetry: Boolean,
        onHold: ((VoiceActionOutcome) -> Unit)?,
    ): CloudTurnResult {
        val claim = conversationAdmission.claimDispatch(prepared, isRetry)
            ?: run {
                // Refused BEFORE a route opened, so routeTurn's own end-of-turn finish never runs:
                // finish the record here, or the registry keeps a live entry per refused turn.
                // No action ran — the turn never routed — so cancelled, not action_failed.
                au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.finishFor(
                    prepared.requestId,
                    cancelled = true,
                    failed = false,
                )
                return CloudTurnResult(VoiceResponse.Silent, CloudRouteActionOutcome.None, succeeded = false)
            }
        if (!claim.ownsDispatch) {
            claim.completion.join()
            // The original owner handles feedback and recognition; a duplicate produces no effects.
            return CloudTurnResult(VoiceResponse.Silent, CloudRouteActionOutcome.None, succeeded = false)
        }
        val owned = claim.turn
        try {
            // THE ACTION RUNS AGAINST THE CONTEXT THE TURN WAS PREPARED UNDER. The prepared turn's
            // `context` is the one snapshot that went on the wire; rebuilding the execution binding
            // from it keeps the wire and the action on the SAME facts. Passing an empty context here
            // (the previous behaviour) executed every server action with `plannedEpisodeId = null`,
            // so every seek_to was refused `episode_binding_missing` on the device while the server
            // had seen a fully bound context -- the seek-drop the trace was built to find.
            // Direct reconstruction, not a re-read of the live player: the binding is WHAT WAS
            // CAPTURED, and a re-read would let a selection change between prepare and dispatch bind
            // the action to an episode the server never saw.
            val wire = owned.context
            val executionContext = PlaybackContext(
                episodeId = wire.episodeId,
                podcastId = wire.podcastId,
                referencePositionMs = wire.referencePositionMs,
                clientPositionMs = wire.clientPositionMs,
                recentReferencePositions = wire.recentReferencePositions,
                previousReferencePositionMs = wire.previousReferencePositionMs,
            )
            return routeTurn(
                request = owned.request,
                context = executionContext,
                hint = owned.routeHint,
                // The origin travels WITH the prepared turn, so a retry is validated against the window it was
                // captured under rather than against whatever is current when it is finally retried.
                capturedOrigin = owned.capturedOrigin,
                isWakeOriginated = false,
                prepared = owned,
                onHold = onHold,
            ).also { claim.completion.complete(Unit) }
        } catch (failure: Throwable) {
            claim.completion.completeExceptionally(failure)
            throw failure
        }
    }

    private suspend fun routeTurn(
        request: String,
        context: PlaybackContext,
        // True when this turn continues an answer still inside its grace window: it RESUMES rather
        // than creating a new conversation.
        isLiveGraceTurn: Boolean = false,
        /** The window this request was CAPTURED under, or null when it was not captured. */
        capturedOrigin: Long? = null,
        /** True when the captured window was opened by a wake: the turn begins a conversation. */
        isWakeOriginated: Boolean = false,
        hint: CloudRouteHint?,
        /** Receives the hold pause's auxiliary fact, when a caller reports it. */
        onHold: ((VoiceActionOutcome) -> Unit)? = null,
        /**
         * An ALREADY PREPARED turn to dispatch instead of building one -- the retry path.
         *
         * Reusing it is the point: its request ID, handle and mode were fixed when it was prepared, so
         * a retry sends the SAME logical request rather than minting a second conversation.
         */
        prepared: CloudRouteTurn? = null,
        /** The admitted client-minted UUID when the caller did not prepare a turn; refused when absent with none prepared. */
        admittedId: String? = null,
        /** The app's UI language, carried on the turn this call builds. Unused when [prepared] is supplied. */
        uiLanguage: String? = null,
        /**
         * PER-SPEECH IDENTITY of the utterance this turn belongs to, carried from the engine.
         * Unused when [prepared] is supplied: the prepared turn carries its own.
         */
        speechStartedAtMs: Long? = null,
    ): CloudTurnResult {
        // The pending confirmation live when the reply arrived. A refusal below (signed out, no
        // base URL, no admitted identity) cancels THIS record and no other: a record begun or
        // replaced meanwhile is not ours to touch.
        val pendingAtStart = pendingConfirmations.current()?.pendingId
        if (prepared == null && admittedId.isNullOrBlank()) {
            // FAIL CLOSED, BEFORE any admission, state write or connection: a turn without a
            // client-owned identity would need the sink to mint one, and a wire request no client
            // log can name is exactly the divergence spec 3b1def9 removes.
            Timber.w("cloud turn refused: no admitted request identity (chars=%d)", request.length)
            cancelPendingBecauseReplyNeverDispatched("no_identity", pendingAtStart)
            return CloudTurnResult(
                feedback = VoiceResponse.Silent,
                action = CloudRouteActionOutcome.None,
                succeeded = false,
            )
        }
        if (resolveBaseUrl().isBlank()) {
            val soon = templateResolver.resolveLocalized(KEY_CLOUD_COMING_SOON, null)
            // The reply cannot reach the cloud: the pending flow is cancelled and nothing executes
            // (voice-intents.md > Multi-turn and Confirmation).
            cancelPendingBecauseReplyNeverDispatched("coming_soon", pendingAtStart)
            return CloudTurnResult(
                feedback = if (soon.text.isBlank()) {
                    VoiceResponse.Earcon(EarconId.ERROR)
                } else {
                    VoiceResponse.Spoken(soon.text, soon.languageTag)
                },
                action = CloudRouteActionOutcome.None,
                succeeded = false,
            )
        }
        // SIGNED-OUT GATE (docs/specs/onboarding.md): a signed-out user's question says the
        // sign-in line and presents the sheet, and is never sent — the server's `unauthorized`
        // code stays a Generic retryable (a signed-IN user with an expired token owes the
        // silent refresh, not a sign-in prompt), so the account state is read HERE, at the
        // entry, like iOS's AccountBlock.signedOut. The utterance's language decides the
        // wording, like every other spoken line.
        if (!isSignedIn()) {
            val resolved = templateResolver.resolveLocalized(KEY_SIGN_IN_REQUIRED, prepared?.sourceLanguage ?: uiLanguage)
            onSignInRequired()
            Timber.i("[CloudRoute] turn refused: signed out; sign-in requested")
            // The reply cannot reach the cloud: the pending flow is cancelled and nothing executes
            // (voice-intents.md > Multi-turn and Confirmation).
            cancelPendingBecauseReplyNeverDispatched("signed_out", pendingAtStart)
            return CloudTurnResult(
                feedback = if (resolved.text.isBlank()) {
                    VoiceResponse.Earcon(EarconId.ERROR)
                } else {
                    VoiceResponse.Spoken(resolved.text, resolved.languageTag)
                },
                action = CloudRouteActionOutcome.None,
                succeeded = false,
            )
        }

        // TERMS HOLD GATE (docs/specs/accounts.md, After "Not now"): the app already knows the
        // account owes a terms acceptance, so a cloud-bound turn is refused HERE — no request is
        // sent — and reported as `terms_outdated`, never as the generic or authentication
        // failure. The line follows the app's visibility: foreground says the notice was opened
        // (and the notice opens via [onTermsHoldEncountered]); background says to open Auris,
        // where the notice returns on the next launch. A turn handled fully on the phone never
        // reaches this gate and opens nothing.
        if (isTermsOutdated()) {
            val resolved = resolveLocalizedLine(
                if (isAppInForeground()) KEY_TERMS_OUTDATED_FOREGROUND else KEY_TERMS_OUTDATED_BACKGROUND,
                prepared?.sourceLanguage ?: uiLanguage,
            )
            onTermsHoldEncountered()
            Timber.i("[CloudRoute] turn refused: terms hold; notice raised")
            // The reply cannot reach the cloud: the pending flow is cancelled and nothing
            // executes (voice-intents.md > Multi-turn and Confirmation) — same rule as the
            // signed-out gate above.
            cancelPendingBecauseReplyNeverDispatched("terms_hold", pendingAtStart)
            return CloudTurnResult(
                feedback = if (resolved.text.isBlank()) {
                    VoiceResponse.Earcon(EarconId.ERROR)
                } else {
                    VoiceResponse.Spoken(resolved.text, resolved.languageTag)
                },
                action = CloudRouteActionOutcome.None,
                succeeded = false,
            )
        }

        // INTERRUPTION SETTLEMENT GATE (cloud-assistant.md > Interruption): a predecessor
        // interrupted on a live socket still owes the server its terminal, and this turn's
        // registration would cancel that turn — closing the socket before the acknowledgement.
        // Wait on the settlement OUTCOME, bounded. The obligation PERSISTS until a follow-up
        // consumes it — a failure (error terminal, refusal, lost transport) that lands before
        // any successor started must still gate the later one — and the successor is the only
        // clearer, so the predecessor always retains something it can resolve. The terminal
        // releases the follow-up to dispatch; anything else — including a bound that expires
        // against a silent socket — discards this follow-up with a local generic failure,
        // terminates the interrupted turn's transport, and never dispatches unacknowledged.
        // PER-SPEECH IDENTITY, CARRIED ON THE UTTERANCE: the onset time stamped where the
        // VAD fired, frozen by the engine before recognition. The gate compares it against
        // THIS sink's monotonic render time of the failure: speech started at or before the
        // render is the late tail (equal counts — the interrupting speech started during the
        // answer); speech started after releases. Null — a turn with no stamped onset —
        // releases too: every production dispatch stamps the onset, so null means "no
        // identity to compare", not "stale speech".
        val carriedSpeechOnsetMs = prepared?.speechStartedAtMs ?: speechStartedAtMs
        turnMutex.withLock { interruptSettlement }?.let { held ->
            turnMutex.withLock { if (interruptSettlement === held) held.successorWaiting = true }
            val outcome = withTimeoutOrNull(SETTLEMENT_WAIT_MS) { held.outcome.await() }
            // Claim and render time are read under the SAME lock settle recorded them with,
            // after the await: settle records the pair BEFORE completing the deferred, so a
            // gate resumed on another dispatcher never sees a completed outcome with no claim.
            // Decide-and-record happens in THIS hold: a terminal landing between separate
            // read and record holds (right at the bound) would record BY_TERMINAL and speak,
            // and a later gate hold could then overwrite it with BY_SUCCESSOR and also play
            // the earcon — two failures. One hold makes either the terminal's claim win (and
            // the gate consumes it) or the gate's BY_SUCCESSOR win (and the provoked
            // terminal stay silent), never both.
            val (claim, failureAtMs) = turnMutex.withLock {
                val c = held.failureClaim
                // A normally SETTLED interrupt never failed, so nothing is recorded: a false
                // "failure reported" entry here would be trusted by the next reader of
                // `lastFailureClaim`. Only a non-settled gate report (the bound-expired /
                // transport-lost discard) stamps BY_SUCCESSOR.
                if (c == FailureClaim.NONE && outcome != SettlementOutcome.SETTLED) {
                    held.failureClaim = FailureClaim.BY_SUCCESSOR
                    lastFailureClaim = held.requestId to FailureClaim.BY_SUCCESSOR
                }
                held.failureClaim to held.failureAtMs
            }
            if (outcome == SettlementOutcome.SETTLED) {
                // A normally settled interrupt (the predecessor's `done` arrived) has no
                // obligation left to enforce: clear it. State hygiene — no reader of a
                // settled obligation exists today (the gate sees an already-completed
                // SETTLED and dispatches; the next onset replaces the object), but leaving
                // it held would let a future settle-path reader act on a dead turn.
                turnMutex.withLock { if (interruptSettlement === held) interruptSettlement = null }
            } else {
                val freshSpeech = carriedSpeechOnsetMs == null || carriedSpeechOnsetMs > failureAtMs
                if (claim == FailureClaim.BY_TERMINAL && freshSpeech) {
                    // The interrupted turn's own error line was the report, and THIS utterance
                    // belongs to speech that started after the render: a fresh question, not
                    // the late tail of the failed one. The obligation is NOT consumed here —
                    // neither a fresh dispatch nor a BY_TERMINAL discard closes the window, so
                    // a late tail arriving afterwards (a pause may split the interrupting
                    // speech into two segments) is still compared and still discards. Onset
                    // times only move forward, so holding until later speech releases it is
                    // safe.
                    Timber.i("[CloudRoute] settlement released: speech started at %d after the failure rendered at %d", carriedSpeechOnsetMs, failureAtMs)
                } else {
                    // THE DISCARD closes the window: REFUSED and BY_SUCCESSOR consume the
                    // obligation here (one held utterance is the whole tail); a BY_TERMINAL
                    // discard keeps it. Its teardown is skipped:
                    // the claim exists only because the predecessor's OWN error terminal
                    // already ran, which ended its transport; with transcription sequential
                    // no other turn is live, so terminating here could only kill a turn that
                    // is not ours to kill.
                    //
                    // The gate read and recorded the claim in the SAME hold above: a NONE
                    // claim became BY_SUCCESSOR here (the gate reporting first), so the
                    // teardown below cannot provoke a second failure — the predecessor's
                    // `connection_lost` settles through `lastFailureClaim` and stays silent,
                    // and the earcon below is the one failure.
                    if (claim != FailureClaim.BY_TERMINAL) {
                        turnMutex.withLock { if (interruptSettlement === held) interruptSettlement = null }
                        activeTransport.getAndSet(null)?.terminate()
                        transportByRequestId.clear()
                    }
                    Timber.w("[CloudRoute] follow-up turn discarded: the interrupted predecessor never settled (%s)", outcome ?: "bound expired")
                    return CloudTurnResult(
                        feedback = when (claim) {
                            // The interrupted turn's own error line already told the user: this
                            // discard is silent — the failure was reported once, first teller wins.
                            FailureClaim.BY_TERMINAL -> VoiceResponse.Silent

                            // Nobody has reported yet (refusal recorded, terminal handed this
                            // gate the report, transport lost): the error earcon is the one failure.
                            else -> VoiceResponse.Earcon(EarconId.ERROR)
                        },
                        action = CloudRouteActionOutcome.None,
                        succeeded = false,
                    )
                }
            }
        }

        // A server Error terminal (or an empty/unanswerable turn) is a REFUSAL: the turn did
        // nothing for the user, so it must not earn recognition downstream.
        var refusedTerminal = false
        // POSITIVE success: success is derived from the ACTUAL completed DONE
        // terminal — never from the absence of a known failure. A flow that ends without Done
        // (EOF), or a turn that never reaches a terminal, is not successful.
        var sawDone = false
        var sawError = false
        // POSITIVE success: recorded only at an actual Done terminal whose
        // outcome is Completed — an Interrupted Done or a transport failure must derive false,
        // never success-by-absence-of-failure.
        var sawDoneCompleted = false
        val myJob = currentCoroutineContext()[Job]
        val myId = turnCounter.incrementAndGet()
        // AUTHORITY IS RESOLVED BEFORE ANY SUCCESSOR-OWNED STATE CHANGES. Registration replaces the
        // active turn and cancels its job, so validating afterwards would let a REJECTED retry cancel
        // the successor it was rejected in favour of -- a refusal that still did damage. The refusal
        // returns here, before the try block, so nothing has been registered, cancelled or held.
        //
        // A REJECTED RETRY TERMINATES and does not fall through to fresh preparation: preparing would
        // mint a second conversation for a request that was already invalidated.
        val originForAdmission = prepared?.capturedOrigin
            ?: capturedOrigin
            ?: conversationAdmission.currentOriginForTest()
        val admitted = if (prepared != null) {
            conversationAdmission.validateForRetry(originForAdmission) ?: run {
                Timber.i("[CloudRoute] retry discarded: its origin is no longer valid")
                return CloudTurnResult(
                    feedback = VoiceResponse.Silent,
                    action = CloudRouteActionOutcome.None,
                    succeeded = false,
                )
            }
        } else {
            conversationAdmission.prepare(
                origin = originForAdmission,
                isLiveGraceTurn = isLiveGraceTurn,
                isWakeOriginated = isWakeOriginated,
            ) ?: run {
                Timber.i("[CloudRoute] turn discarded: its origin was superseded before admission")
                return CloudTurnResult(
                    feedback = VoiceResponse.Silent,
                    action = CloudRouteActionOutcome.None,
                    succeeded = false,
                )
            }
        }
        // THE TURN'S ACTION OUTCOME IS THREE-VALUED, not a flag. A Boolean collapses "the action was
        // confirmed performed" with "the action was attempted and its outcome is unknown", so an
        // unknowable execution would be reported as DELIVERED -- claiming a success nobody observed.
        var actionOutcome = ActionOutcome.None

        // Raised where a three-way outcome is KNOWN; the Boolean `executeAction` result cannot express it.
        fun noteOutcome(outcome: ActionOutcome) {
            actionOutcome = mergeActionOutcome(actionOutcome, outcome)
        }
        var handledResult = false
        var audioPlayed = false
        var outcome: VoiceResponse? = null
        // The read-back a confirmed-required operation earns (voice-intents.md > feedback): the
        // CONFIRM_REQUIRED earcon and the app's own question. Raised by executeAction when it
        // begins a pending confirmation; the turn's outcome speaks it instead of staying silent.
        var pendingConfirmationFeedback: VoiceResponse? = null
        // The pending_id THIS TURN began: a confirmation the listener never heard read back must
        // not stay live (voice-intents.md > feedback), so the exit path cancels it when the
        // read-back was not this turn's feedback.
        var begunPendingConfirmationId: String? = null
        // THE PENDING CONFIRMATION THIS TURN CARRIED (if any): a turn that carried one and ends
        // without a matching resolution cancels the pending flow and executes nothing
        // (cloud-assistant.md). Captured so the exit path settles it against the exact record the
        // turn named, never whatever is current at exit. Set where the turn is built (the fallback
        // path also builds one below).
        var carriedPendingConfirmation: CloudPendingConfirmation? = null
        var pendingResolutionSeen = false
        // Whether the one resolution named the record THIS turn carried. A resolution for another
        // (stale) pending_id settles nothing of this turn's, so the end-of-turn cancel still runs
        // for the carried record.
        var pendingResolutionMatchedCarried = false
        var pendingResolutionFeedback: VoiceResponse? = null
        // A local playback failure is a DIFFERENT fact from the turn's server terminal outcome, so it
        // is tracked separately: the server result is preserved and reported as its own outcome, and
        // the local failure is surfaced alongside it rather than replacing or replaying anything.
        var localPlaybackFailed = false
        audioPlayer?.onWriteFailure = { frames ->
            localPlaybackFailed = true
            Timber.w("[CloudRoute] answer audio was cut short by a sink refusal at %d frames", frames)
        }

        var endReason = Reason.TurnEnded
        // Hoisted for catch-block diagnostics: the request ID is needed even if setup throws.
        val diagnosticRequestId: String? = prepared?.requestId ?: admittedId
        val diagnosticOrigin: Long? = prepared?.capturedOrigin ?: capturedOrigin
        val graceHold = gracePeriodSignal?.holdCloudTurn(prepared?.capturedOrigin ?: capturedOrigin, owner = myId)

        // Everything from registration onward sits inside the cleanup path: a
        // throw or cancellation during setup (context build, route opening, the
        // initial pause) must still release ownership and restore audio, or the
        // successor could inherit a paused player with no owner.
        // TURN-LOCAL timing id, declared at function scope so the finally can finish THIS id
        // rather than whatever the shared field holds at exit — a superseded turn must not
        // publish its successor's table.
        var myTimingRequestId: String? = null
        try {
            // A newer turn supersedes the previous one. Registration and the
            // initial pause share the turn mutex, so a predecessor's suspending
            // restore cannot land between them.
            val previous = turnMutex.withLock {
                val previousTurn = activeTurn
                activeTurn = myJob
                activeTurnId = myId
                // STOP AT TRANSFER (reviewer 4357641034): the predecessor's buffered answer must
                // stop the moment ownership moves, not when the successor exits. A successor whose
                // server stream stalls otherwise keeps the predecessor's answer playing through the
                // successor's whole turn and ahead of its own reply. Stopping under the same mutex
                // that publishes the new owner means the stop cannot interleave with a
                // predecessor's suspending restore or a later registration.
                if (previousTurn != null && previousTurn !== myJob) {
                    audioPlayer?.stop()
                }
                // A NEW turn owns audibility from here: the predecessor's audio, playing or not,
                // is no longer this sink's answer to interrupt, and its user speech stopped if
                // it was still playing.
                playingRequestId = null
                playingConversationId = null
                bargeInStoppedRequestId = null
                // THIS REGISTRATION ADOPTS A PENDING CLAIM -- only ITS OWN (voice-intents.md,
                // "A barge-in takes over the hold"): the claimed capture id must be the capture
                // this turn dispatches for. Another turn registering first (a live-grace turn, a
                // retry) leaves the claim unowned -- the engine releases it when that capture's
                // invocation ends. From here only THIS turn's exits release the claim or adopt
                // it at commitment.
                val ho = handover
                if (ho is HandoverState.Claimed && ho.captureId != null && ho.captureId == prepared?.captureId) {
                    handover = HandoverState.Owned(myId)
                }
                previousTurn
            }
            // The live origin is declared here ONLY when the caller supplied no captured window. With
            // a captured origin, the window belongs to the DIALOG REQUEST's registration -- declaring
            // the sink's own counter would overwrite it and make every captured request look stale.
            if (capturedOrigin == null) {
                conversationAdmission.beginOrigin(myId)
            }
            if (previous != null && previous !== myJob) previous.cancel()

            val routeContext = buildRouteContext(context)
            // The turn's WIRE identity: the frame's `turn_id` is this value, and a turn-scoped
            // action frame must be attributed against it. Read straight off the turn that was built
            // (the admitted identity, prepared or supplied), so the two cannot drift.
            var myRequestId: String? = prepared?.requestId ?: admittedId
            // Prepared HERE, from this turn's captured origin -- not resolved at send time, where a
            // retry or a superseded origin would borrow whichever handle was then current. A turn whose
            // origin is no longer live is discarded rather than admitted against someone else's handle.
            // The origin is the one the REQUEST was captured under, supplied by the caller that knows
            // the dialog window -- NOT the sink's own turn counter, which increments per execution and
            // therefore cannot express "this request belongs to the window it was registered in". A
            // request with no captured window falls back to the declared-live origin.
            // The admission was resolved BEFORE registration (see above), so a refusal has already
            // returned without touching the active turn.
            val origin = prepared?.capturedOrigin
                ?: capturedOrigin
                ?: conversationAdmission.currentOriginForTest()
            val admission = admitted
            val turn = prepared ?: CloudRouteTurn(
                request = request,
                context = routeContext,
                conversationId = admission.conversationId,
                conversationMode = admission.mode,
                capturedOrigin = origin,
                // THE ADMITTED UTTERANCE IDENTITY, unchanged (spec 3b1def9/f47e972): stable per
                // logical turn, a transport retry reuses it, and the server rejects a repeat rather
                // than re-executing (no auto-retry is attempted by this client).
                requestId = admittedId!!,
                // No structured-results surface is rendered client-side, so no
                // result capability is advertised.
                capabilities = emptyList(),
                routeHint = hint,
                uiLanguage = uiLanguage,
                pendingConfirmation = pendingConfirmationForWire(),
            )
            Trace.record(Event(Kind.Turn, Reason.TurnStarted, Source.Cloud, generation = origin, owner = myId, requestId = turn.requestId))
            carriedPendingConfirmation = turn.pendingConfirmation
            // Which conversation the turn asks the worker to create or resume: a resume of an id the
            // worker no longer has is refused, and without this line the phone cannot say which id it sent.
            Timber.i("[CloudRoute] turn conversation=%.8s mode=%s request=%.8s", turn.conversationId, turn.conversationMode.wireValue, turn.requestId)
            au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.markFor(turn.requestId, au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.Stage.TurnStarted, au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.clockNanos())
            // From here until the turn ends, FIRST AUDIBLE belongs to this request.
            myTimingRequestId = turn.requestId
            activeTimingRequestId.set(turn.requestId)
            // The pair this turn carries is now the LIVE one: a create establishes the conversation, and
            // recording it here covers both entry paths, including a replacement after a failed create.
            conversationAdmission.noteSending(turn)

            // THE PAUSE IS TAKEN AT COMMITMENT, BEFORE THE ROUTE OPENS -- the answer must be heard
            // over a paused episode, and the hold's own episode binding is read at commitment (a
            // selection that moves while the answer plays must NOT move the hold onto it).
            //
            // The waiting is inside the PAUSE, not on the socket: a listener pause can wait on a
            // stuck play-queue load, and the route must not. The deadline bounds that wait so a
            // wedged pause cannot swallow the turn; the hold is recorded first, so it is released
            // whatever happens next.
            val holdSettled = kotlinx.coroutines.CompletableDeferred<Unit>()
            // The failure is carried OUT through this deferred, not rethrown across the scope:
            // an exception that crosses a coroutineScope boundary is rethrown by the scope as a
            // COPY (same message, original as cause), which would break error identity downstream.
            val routeFailure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
            coroutineScope {
                launch {
                    try {
                        turnMutex.withLock {
                            // THE COMMITMENT ADOPTS AN OWNED HANDOVER: the registration bound the
                            // claim to this turn, so only THIS turn's hold decision reaches it. The
                            // episode binding, the command revision and the privacy latch are the
                            // INTERRUPTED turn's -- the was-playing state the hold was taken under
                            // must not be re-sampled past what happened since. No second pause: the
                            // player is already held. This turn's normal exits release the hold.
                            // ONLY an OWNED handover commits (voice-intents.md): a Waiting handover
                            // belongs to the retained capture, whose dispatch claims it at entry --
                            // a turn that never claimed must not silently take the hold.
                            val ho = handover
                            if (ho is HandoverState.Owned && ho.turnId == myId &&
                                playerAutoPaused && activeTurnId == myId
                            ) {
                                handover = null
                            } else if (activeTurnId == myId && !playerAutoPaused && isHostPlaying() && !isPrivacyClosed()) {
                                privacyClosuresAtPause = privacyClosureCount()
                                pauseCommandRevision = playbackCommandRevision()
                                // The obligation goes first, so a turn that dies mid-pause still
                                // releases the hold it claimed. The episode is recorded WITH the hold,
                                // so the release resumes only what the hold paused (voice-intents.md, "A barge-in takes over the hold": a change
                                // to another episode ends the hold as a no-op).
                                playerAutoPaused = true
                                heldEpisodeId = context.episodeId?.takeIf { it.isNotEmpty() }
                                // One hold, one suppression: a server `pause` from an EARLIER turn (a
                                // turn with no hold of its own) must not leak into THIS turn's restore
                                // -- it would keep the episode paused after a normal answer. A hold THIS
                                // turn takes starts its own ownership of the release.
                                serverPausedOverHold = false
                                // A pause that never returns must not swallow the answer: past the
                                // deadline the turn proceeds and the answer plays -- losing the answer
                                // is worse than playing it over a not-yet-paused episode. The hold
                                // stays claimed, so the release is still owed and still guarded.
                                // The ACTUAL wait is measured, not assumed: the deadline is the
                                // bound, but what the log reports is how long the pause really ran.
                                val pauseStartedAtNanos = au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.clockNanos()
                                if (withTimeoutOrNull(HOLD_PAUSE_DEADLINE_MS) { playbackSink.pauseAsHold(onHold) } == null) {
                                    val waitedMs =
                                        (au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.clockNanos() - pauseStartedAtNanos) / 1_000_000L
                                    Timber.w(
                                        "[VoicePipeline] hold pause exceeded %d ms (waited %d ms) (request %.8s, episode %s); proceeding without the pause",
                                        HOLD_PAUSE_DEADLINE_MS,
                                        waitedMs,
                                        turn.requestId,
                                        heldEpisodeId ?: "-",
                                    )
                                }
                                au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.markFor(
                                    turn.requestId,
                                    au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.Stage.HoldPaused,
                                    au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.clockNanos(),
                                )
                            }
                        }
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        routeFailure.set(t)
                    } finally {
                        holdSettled.complete(Unit)
                    }
                }
                // The route opens at once, and the COLLECT starts at once: the flow is cold, so the
                // socket connect only happens when collection begins. The hold's SUSPENSION is what
                // may hang, never the connect.
                val events = openRoute(turn)

                // Flow.collect's action is crossinline — cannot return@routeTurn from it.
                try {
                    events.collect { event ->
                        // THE HOLD DECISION SETTLES BEFORE THE FIRST EVENT IS HANDLED. The wait lives
                        // INSIDE the collector, not before it: collecting at once is what opens the
                        // socket without waiting on the pause, and awaiting here keeps the ordering
                        // guarantee -- the hold's metadata is sampled before any event can move the
                        // state it reads, and a turn that dies mid-stream still releases the hold it
                        // claimed instead of skipping the decision entirely.
                        holdSettled.await()
                        if (outcome != null) return@collect
                        when (event) {
                            // A structured results frame carries nothing this client renders: no result
                            // capability is advertised, so the server should not send one. Ignore it and
                            // wait for the terminal.
                            is CloudRouteEvent.Result -> {}

                            is CloudRouteEvent.PendingResolution -> {
                                // THE SERVER'S ANSWER TO THIS TURN'S `pending_confirmation`. It
                                // authorizes nothing by itself: `confirm` executes only when its
                                // pending_id matches the app's own live record, and every other
                                // outcome cancels the flow without executing anything
                                // (cloud-assistant.md, Confirmation and clarification ownership).
                                // At most one per turn; a second one is refused outright.
                                if (pendingResolutionSeen) {
                                    Trace.record(
                                        Event(Kind.Turn, Reason.ActionRefused, Source.Cloud, generation = origin, owner = myId, requestId = turn.requestId, feedbackKind = "pending_resolution_duplicate"),
                                    )
                                    return@collect
                                }
                                pendingResolutionSeen = true
                                if (event.pendingId == carriedPendingConfirmation?.pendingId) {
                                    pendingResolutionMatchedCarried = true
                                }
                                val resolutionKind = event.outcome.wireValue
                                Trace.record(
                                    Event(Kind.Turn, Reason.ActionReceived, Source.Cloud, generation = origin, owner = myId, requestId = turn.requestId, feedbackKind = "pending_resolution/$resolutionKind"),
                                )
                                pendingResolutionFeedback = when (event.outcome) {
                                    CloudRouteEvent.PendingResolutionOutcome.Confirm -> {
                                        // BOUND TO THE EXACT RECORD: a confirm naming another (stale)
                                        // pending_id executes nothing and leaves the live one alone.
                                        val confirmed = pendingConfirmations.takeMatching(event.pendingId)
                                        if (confirmed == null) {
                                            Trace.record(
                                                Event(Kind.Turn, Reason.ActionRefused, Source.Cloud, generation = origin, owner = myId, requestId = turn.requestId, feedbackKind = "pending_resolution_stale"),
                                            )
                                            null
                                        } else {
                                            executeConfirmedOperation(confirmed)
                                        }
                                    }

                                    CloudRouteEvent.PendingResolutionOutcome.Deny,
                                    CloudRouteEvent.PendingResolutionOutcome.Cancel,
                                    -> {
                                        pendingConfirmations.cancelIfMatching(event.pendingId)
                                        // The server adds no speech for deny/cancel: the app speaks nothing.
                                        VoiceResponse.Silent
                                    }

                                    CloudRouteEvent.PendingResolutionOutcome.NewCommand -> {
                                        pendingConfirmations.cancelIfMatching(event.pendingId)
                                        // Cancelled without executing; the same turn handles the utterance
                                        // as an ordinary request, so the turn's own outcome stands.
                                        null
                                    }
                                }
                            }

                            is CloudRouteEvent.Connected -> {
                                // Handshake acknowledgement, and the frame that carries the codec the
                                // server negotiated. Propagate it so the player builds the right decoder
                                // and sample rate before any binary frame arrives.
                                audioPlayer?.setCodec(event.codec)
                                // THE HANDSHAKE IS WHAT MAKES THE CONVERSATION RESUMABLE. Until it arrives the
                                // worker has no conversation for the id this client minted, so a follow-up
                                // creates a fresh one rather than resuming something that does not exist.
                                conversationAdmission.acknowledge(turn.conversationId)
                                // Auth/socket diagnostics are recorded by the transport observer at
                                // actual onOpen/send callbacks, not here at the sink's Connected event.
                            }

                            is CloudRouteEvent.Action -> {
                                // A `turn_id` names the turn an action frame belongs to, so a frame for
                                // another turn is ignored outright: it is not this turn's operation, and
                                // acting on it would run someone else's command. The answer's hold is
                                // the CLIENT's, taken at commitment -- the server never sends one -- so
                                // whatever arrives here is a listener-requested operation.
                                if (event.turnId != null && event.turnId != myRequestId) {
                                    return@collect
                                }
                                // OBSERVABILITY: an action the app cannot see cannot be debugged. Every
                                // decoded action frame is traced here, before any guard, so a drop further
                                // down is provably a DROP rather than a frame that never arrived.
                                // THE BINDING TRAVELS ON THE LINE: `ep=` names the episode the action was
                                // planned against (the turn's wire context), or `-` when the turn carried
                                // none. A refusal like episode_binding_missing against `ep=-` is then a
                                // statement about the PREPARED context, not a guess about the player -- and
                                // `ep=` with a refusal names the guard, not the capture. The identifier is
                                // the same UUID class the line already carries in request_id.
                                val boundEpisode = context.episodeId?.takeIf { it.isNotEmpty() } ?: "-"
                                Trace.record(
                                    Event(
                                        Kind.Turn,
                                        Reason.ActionReceived,
                                        Source.Cloud,
                                        generation = diagnosticOrigin,
                                        owner = myId,
                                        requestId = diagnosticRequestId,
                                        feedbackKind = "${actionToken(event.tool)}/${actionToken(event.action)}/ep=$boundEpisode",
                                    ),
                                )
                                // A `pause` action is a pause the LISTENER asked for, routed through the
                                // same executeAction path as every other operation. The answer's own hold
                                // is the client's, taken at commitment -- the server never sends one for
                                // it -- so a pause arriving mid-turn releases this turn's obligation: the
                                // episode stays paused at the turn's end, and a resume the listener asks
                                // for keeps playing at release.
                                // Only a *performed* action counts: executeAction ignores an unknown tool,
                                // an unknown action, missing parameters and superseded turns, and an ignored
                                // action followed by a blank Done must not pass for a turn that delivered
                                // something.
                                val actionResult = executeAction(
                                    event.tool,
                                    event.action,
                                    event.params,
                                    myId,
                                    plannedEpisodeId = context.episodeId,
                                    requestId = diagnosticRequestId,
                                    origin = diagnosticOrigin,
                                    // The READ-BACK is spoken in the APP language (voice-intents.md >
                                    // feedback: "it speaks ... in the app language"), the turn's
                                    // uiLanguage; the utterance's own language is kept on the pending
                                    // record for the result line's language.
                                    sourceLanguage = turn.sourceLanguage,
                                    confirmationLanguage = turn.uiLanguage ?: turn.sourceLanguage,
                                    onPendingConfirmation = { feedback, pendingId ->
                                        pendingConfirmationFeedback = feedback
                                        begunPendingConfirmationId = pendingId
                                    },
                                )
                                // THE BOOLEAN IS NOT EVIDENCE OF CONFIRMATION. `executeAction` returns true
                                // for an action it DISPATCHED, including one whose outcome is unknown -- so
                                // noting Confirmed from `true` and then noting Unknown recorded BOTH for a
                                // single unknown action, and Confirmed is the one a caller reads as success.
                                //
                                // ORDERED, NOT MERGED: an unknown outcome suppresses the confirmation claim,
                                // because the stronger observation is the one that says "we could not tell".
                                // THE TYPED RESULT IS THE ANSWER, consumed directly: Confirmed only for an action
                                // the sink OBSERVED, Unknown for one it dispatched without learning the outcome,
                                // None otherwise. No `true`-then-Unknown ordering is needed or wanted.
                                noteOutcome(actionResult)
                            }

                            is CloudRouteEvent.AudioFrame -> {
                                // Binary audio on the turn socket: submit to the player for buffered
                                // playback (the assistant's reply is delivered as audio, not tokens).
                                // The host is already PAUSED -- the hold went in at commitment -- so the
                                // answer is heard over silence, never over ducked audio.
                                //
                                // OWNERSHIP-SERIALIZED MUTATION: the ownership check
                                // AND the submit/play mutation run inside the same turnMutex block
                                // the successor's transfer uses, so a predecessor already processing a
                                // frame cannot submit or play AFTER the successor's transfer stop and
                                // restart stale buffered audio. Holding the lock for a standalone check
                                // alone could still race the transfer; the mutation itself must be inside.
                                // THE ANSWER WAITS FOR THE PAUSE, not the socket: the route opened at
                                // once, so an early frame can beat the hold's suspending pause here.
                                // Waiting OUTSIDE the mutex — the pause holds the mutex itself — keeps
                                // the connect off the pause's critical path without ever playing over
                                // the episode.
                                holdSettled.await()
                                turnMutex.withLock {
                                    if (activeTurnId != myId) return@collect
                                    // The user's speech already stopped THIS answer while its socket
                                    // was live: the server has been told, and the frames still in flight
                                    // must not restart what the user silenced.
                                    if (bargeInStoppedRequestId == turn.requestId) return@collect
                                    if (!audioPlayed) {
                                        audioPlayed = true
                                    }
                                    audioPlayer?.submitFrame(event.bytes)
                                    audioPlayer?.play()
                                    // From the first play, THIS answer is what a speech onset interrupts.
                                    playingRequestId = turn.requestId
                                    playingConversationId = turn.conversationId
                                    // Audio submission boundary: play() called on the cloud audio player.
                                    // This is a submission/request, not confirmed audible output.
                                    if (audioPlayer != null) {
                                        Trace.record(Event(Kind.Turn, Reason.TurnFeedbackSelected, Source.Cloud, generation = origin, owner = myId, requestId = turn.requestId, feedbackKind = "cloud_audio_submitted"))
                                    }
                                }
                            }

                            is CloudRouteEvent.Done -> {
                                sawDone = true
                                if (event.outcome == CloudRouteEvent.Outcome.Completed) sawDoneCompleted = true
                                // Terminal diagnostics are recorded at the actual decode point in
                                // WebSocketCloudTurnTransport.onMessage — not here at sink consumption.
                                analytics.recordTurn(
                                    outcome = if (event.outcome == CloudRouteEvent.Outcome.Completed) "done" else "interrupted",
                                    inputTokens = event.inputTokens,
                                    outputTokens = event.outputTokens,
                                )
                                val interrupted = event.outcome == CloudRouteEvent.Outcome.Interrupted
                                if (interrupted) {
                                    audioPlayer?.stopForSpeechInterruption()
                                    playingRequestId = null
                                    playingConversationId = null
                                }
                                // The turn's terminal ends the live-interrupt path: the server has
                                // finished the turn, so the socket cannot carry a mid-turn interrupt any
                                // more. From here a speech onset during buffered playback is the
                                // pending-report path — the exchange teardown would close the socket
                                // shortly anyway, but the terminal is the moment the CONTRACT changes.
                                transportByRequestId.remove(turn.requestId)?.let { own ->
                                    // Clear only THIS turn's transport: a successor may have registered
                                    // between our set and here, and its live socket is not ours to take.
                                    activeTransport.compareAndSet(own, null)
                                }
                                // The terminal `done` — interrupted or a racing completed one — is the
                                // settlement acknowledgement: it releases a waiting successor.
                                settleInterruptedTurn(turn.requestId, SettlementOutcome.SETTLED, turn.conversationId, handToSuccessor = false)
                                // SERVER COMPLETION IS NOT LOCAL PLAYBACK COMPLETION: the host player
                                // stays held until the answer's own audio has drained, so the episode never
                                // plays over the answer's buffered tail. An interrupted turn (or one whose
                                // audio never started) discards without draining and releases the hold
                                // in the finally.
                                // Wait for the output to be OBSERVED to have played the submitted frames.
                                // drainAndStop submitted the frames and stopped immediately -- submission is
                                // not playback, and the tail still in the device buffer was cut off. Per the
                                // completion ruling, the turn ends normally only when the playback head
                                // reaches what was written; an unconsumed or unmeasurable result is recorded
                                // on the local axis, like a refused write, without rewriting the server's
                                // terminal outcome.
                                if (audioPlayed && !interrupted) {
                                    val sink = audioPlayer
                                    val completion = sink?.let {
                                        try {
                                            it.drainAndAwaitCompletion()
                                        } catch (c: kotlinx.coroutines.CancellationException) {
                                            throw c
                                        } catch (e: Exception) {
                                            Timber.w(e, "[CloudRoute] awaiting playback completion failed")
                                            CloudAudioPlayer.Completion.Unknown
                                        }
                                    } ?: CloudAudioPlayer.Completion.Unknown
                                    // The drain suspends; ownership can move across it. Nothing to release
                                    // here any more: the hold is the chain's, and only the CURRENT owner's
                                    // finally releases it, under the same mutex that serializes the
                                    // successor's registration.
                                    if (completion != CloudAudioPlayer.Completion.Consumed &&
                                        completion != CloudAudioPlayer.Completion.Interrupted
                                    ) {
                                        Timber.w(
                                            "[CloudRoute] playback ended %s (head unobserved or lagging)",
                                            completion,
                                        )
                                        localPlaybackFailed = localPlaybackFailed ||
                                            completion == CloudAudioPlayer.Completion.Unconsumed
                                    }
                                }
                                // The local playback failure is reported on its own axis, so the server's
                                // terminal outcome is preserved rather than being rewritten by a local
                                // fault. It is not a replay trigger either: the answer is simply reported
                                // as not fully delivered.
                                if (localPlaybackFailed) {
                                    Timber.w("[CloudRoute] turn completed on the server but its audio was cut short locally")
                                }
                                outcome = when {
                                    interrupted -> VoiceResponse.Silent

                                    localPlaybackFailed -> VoiceResponse.Earcon(EarconId.ERROR)

                                    // A `pending_resolution` this turn carried decides what the app
                                    // says itself: the result line on `confirm`, silence on
                                    // deny/cancel, and the ordinary outcome on new_command (null).
                                    pendingResolutionFeedback != null -> pendingResolutionFeedback

                                    // A confirmation the app just BEGAN: the CONFIRM_REQUIRED earcon
                                    // and the app's own read-back question, with nothing else to hear
                                    // (voice-intents.md > feedback).
                                    pendingConfirmationFeedback != null -> pendingConfirmationFeedback

                                    audioPlayer?.audioWritten == true -> VoiceResponse.Silent

                                    audioPlayer != null -> {
                                        // WebSocket path expected audio but none arrived —
                                        // explicit failure rather than speaking leftover tokens.
                                        VoiceResponse.Earcon(EarconId.ERROR)
                                    }

                                    // The turn delivered something else — an action it actually performed,
                                    // or a result it rendered. Silence is right: that was the answer.
                                    // A CONFIRMED action or a rendered result is the answer. An UNKNOWN action is
                                    // reported as delivered too -- the turn DID dispatch it, and saying "nothing
                                    // happened" would invite a repeat -- but the two are distinguished in the
                                    // value rather than merged, so a caller can tell them apart.
                                    actionOutcome != ActionOutcome.None || handledResult -> VoiceResponse.Silent

                                    else -> {
                                        // No audio and nothing done: an unexpected empty turn, not a search
                                        // that found nothing. The server's guard should make this
                                        // unreachable; malformed empty turns fail explicitly. Same
                                        // localized-or-earcon rule as the other spoken fallbacks: never
                                        // speak base-language prose on a device set to another language.
                                        val resolved = resolveLocalizedLine(KEY_CLOUD_INCOMPLETE_TURN, turn.sourceLanguage)
                                        refusedTerminal = true
                                        if (resolved.text.isBlank()) VoiceResponse.Earcon(EarconId.ERROR) else VoiceResponse.Spoken(resolved.text, resolved.languageTag)
                                    }
                                }
                                // Transport boundary: feedback/render decision made for this turn.
                                val doneFeedbackKind = when (outcome) {
                                    is VoiceResponse.Silent -> "silent"
                                    is VoiceResponse.Spoken -> "spoken"
                                    is VoiceResponse.Earcon -> "earcon_${(outcome as? VoiceResponse.Earcon)?.id?.name ?: "unknown"}"
                                    else -> outcome?.let { it::class.simpleName } ?: "unknown"
                                }
                                Trace.record(Event(Kind.Turn, Reason.TurnFeedbackSelected, Source.Cloud, generation = origin, owner = myId, requestId = turn.requestId, feedbackKind = doneFeedbackKind))
                            }

                            is CloudRouteEvent.Error -> {
                                // Terminal diagnostics are recorded at the actual decode point in
                                // WebSocketCloudTurnTransport.onMessage — not here at sink consumption.
                                // Local Error events (missing-token, parse) do NOT fire server terminal.
                                sawError = true
                                endReason = Reason.TurnFailed
                                // Code only: the server's message can carry upstream
                                // detail derived from the user's request or account,
                                // and it is already spoken/shown where it belongs.
                                // A server-signalled result state, not a client defect:
                                // keep it visible without putting a normal turn outcome
                                // at error level.
                                Timber.w(
                                    "CloudRouteSink: turn error code=%s",
                                    CloudRouteErrorCodes.normalizeForLog(event.code),
                                )
                                analytics.recordTurn(outcome = "error")
                                // ONE FAILURE PER INTERRUPT (final rule): ANY error terminal drops the
                                // pending interruption report with it — the exchange was unrecorded, so
                                // the correction is stale no matter the code. Only an `internal_error`
                                // hands the REPORT to a successor waiting at the gate (the server never
                                // recorded the turn, so the successor's generic failure is the honest
                                // one); every other code's own rendering is the report, and its discard
                                // stays silent. The claim is recorded inside settle, atomically with the
                                // settlement's completion, so both arrival orders end at one failure.
                                // `connection_lost` is CLIENT-authored (the transport synthesizes it on
                                // socket loss). Like `internal_error`, the exchange may never have been
                                // recorded and the client cannot tell, so it hands the report to a
                                // waiting successor exactly like `internal_error` — and like EVERY
                                // error terminal, it drops the pending correction with it.
                                val (failureClaim, failureAlreadyReported) = settleInterruptedTurn(
                                    turn.requestId,
                                    SettlementOutcome.FAILED,
                                    turn.conversationId,
                                    handToSuccessor = event.code == CloudRouteErrorCodes.INTERNAL_ERROR ||
                                        event.code == CloudRouteErrorCodes.CONNECTION_LOST,
                                )
                                // The worker no longer holds this conversation. Forget it so the next request creates
                                // a new one; the refused request itself is never resubmitted.
                                if (event.code == CloudRouteErrorCodes.CONVERSATION_EXPIRED) {
                                    conversationAdmission.forgetConversation(turn.conversationId)
                                }
                                // The client speaks its own words for every failure and never the server's
                                // `message`. That field is user-facing on the edge and upstream detail on the
                                // assistant ("catalog provider: status 401 for
                                // /api/catalog/podcasts/<uuid>/episodes"), and no client can tell those two
                                // apart without knowing which service it reached. So: a template for the
                                // code, then a generic local line, then the earcon — untrusted text is never
                                // spoken, and a code nobody has seen yet still says something.
                                // THE UTTERANCE'S LANGUAGE, not the device locale: the refusal is spoken
                                // in the language the user spoke (spec 54287f13). Falls back to the default
                                // line when the language is missing or unsupported.
                                // The terms refusal is the updated-terms notice speaking
                                // (docs/specs/accounts.md, After "Not now"), not the error table:
                                // the line follows the app's VISIBILITY — foreground says the
                                // notice was opened, background says to open Auris — and the
                                // notice/notification rises through [onTermsHoldEncountered]
                                // (the transport's [onTermsOutdated] has already marked the gate).
                                val resolvedError = if (event.code == CloudRouteErrorCodes.TERMS_OUTDATED) {
                                    resolveLocalizedLine(
                                        if (isAppInForeground()) KEY_TERMS_OUTDATED_FOREGROUND else KEY_TERMS_OUTDATED_BACKGROUND,
                                        turn.sourceLanguage,
                                    )
                                } else {
                                    resolveLocalizedLine(KEY_CLOUD_ERROR_PREFIX + event.code, turn.sourceLanguage)
                                        .takeIf { it.text.isNotBlank() }
                                        ?: resolveLocalizedLine(KEY_CLOUD_ERROR_GENERIC, turn.sourceLanguage)
                                }
                                val spoken = resolvedError.text
                                // Rendered already means the user was told; adding a sound would say it again.
                                // A claim recorded EARLIER for THIS request (the refusal's discard, the
                                // terminal that handed the report to the gate, or an earlier terminal of
                                // the same turn) means the failure was already reported: this arm stays
                                // silent. A claim recorded by THIS settle is this arm's own report: render.
                                outcome = when {
                                    failureAlreadyReported || failureClaim == FailureClaim.BY_SUCCESSOR -> VoiceResponse.Silent
                                    spoken.isBlank() -> VoiceResponse.Earcon(EarconId.ERROR)
                                    else -> VoiceResponse.Spoken(spoken, resolvedError.languageTag)
                                }
                                // The notice/notification rises only when THIS arm actually rendered the
                                // refusal (docs/specs/accounts.md, After "Not now"): a turn another failure
                                // already reported stays silent and must not re-offer the notice.
                                if (event.code == CloudRouteErrorCodes.TERMS_OUTDATED && outcome !is VoiceResponse.Silent) {
                                    onTermsHoldEncountered()
                                }
                                // Transport boundary: feedback/render decision made for error turn.
                                val errorFeedbackKind = when (outcome) {
                                    is VoiceResponse.Silent -> "silent"
                                    is VoiceResponse.Spoken -> "spoken"
                                    is VoiceResponse.Earcon -> "earcon_${(outcome as? VoiceResponse.Earcon)?.id?.name ?: "unknown"}"
                                    else -> outcome?.let { it::class.simpleName } ?: "unknown"
                                }
                                refusedTerminal = true
                                Trace.record(Event(Kind.Turn, Reason.TurnFeedbackSelected, Source.Cloud, generation = origin, owner = myId, requestId = turn.requestId, feedbackKind = errorFeedbackKind))
                            }
                        }
                    }
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    // Swallowed HERE so the scope completes normally; the original is rethrown
                    // outside the boundary, where its identity survives.
                    routeFailure.set(t)
                }
            }

            // OUTSIDE the scope, where a rethrown failure crosses no boundary and keeps its
            // identity (the scope copies exceptions that cross it).
            routeFailure.get()?.let { throw it }
        } catch (cancelled: CancellationException) {
            endReason = Reason.TurnCancelled
            // Transport boundary: turn retired by cancellation before server terminal.
            Trace.record(Event(Kind.Turn, Reason.TurnRetired, Source.Cloud, generation = diagnosticOrigin, owner = myId, requestId = diagnosticRequestId, errorCode = "cancelled"))
            throw cancelled
        } catch (failure: Exception) {
            endReason = Reason.TurnFailed
            // Transport boundary: turn retired by failure before server terminal.
            Trace.record(Event(Kind.Turn, Reason.TurnRetired, Source.Cloud, generation = diagnosticOrigin, owner = myId, requestId = diagnosticRequestId, errorCode = "exception"))
            throw failure
        } finally {
            // Any exit path — normal return, upstream cancellation, timeouts,
            // unexpected throws — must not leave playback paused silently.
            // NonCancellable: the resume path itself suspends (play-queue loads),
            // and on a cancelled turn it must still run to completion.
            //
            // Ownership check and restore happen under one mutex, so no newer
            // turn can register and pause while this restore is suspended in
            // resume(); only the current turn touches audio state, and it clears
            // its own registration as it goes.
            try {
                withContext(NonCancellable) {
                    // A dispatch that CLAIMED the handed-over hold and died BEFORE its commitment
                    // (the hold decision never adopted it) releases it here: every pre-commitment
                    // exit -- claim refusal, prepare failure, transport failure, cancellation --
                    // gives the player back exactly once, so a failed dispatch cannot strand the
                    // episode paused. Inside the NonCancellable section: a cancelled turn's first
                    // suspending call would otherwise throw and skip this release AND the cleanup
                    // below, leaving a handover turn's restore half-done.
                    turnMutex.withLock {
                        // ONLY THIS TURN'S CLAIM (voice-intents.md, "A barge-in takes over the hold"): a
                        // cancelled predecessor, or a terminal that lands while the successor is between
                        // claim and commitment, must not release the successor's hold -- that is the
                        // resume-between-answers blip. A claim THIS registration adopted and never
                        // carried to commitment (admission refusal, prepare failure, transport throw,
                        // cancellation) releases here, exactly once.
                        val ho = handover
                        if (ho is HandoverState.Owned && ho.turnId == myId) {
                            handover = null
                            restoreTransientAudioState(privacyInvalidatedSince(privacyClosuresAtPause))
                        }
                    }
                    turnMutex.withLock {
                        if (activeTurnId == myId) {
                            // Stop cloud audio if it was playing but the turn ended abnormally
                            // (cancellation, timeout, error). The PLAYER belongs to the chain, not
                            // to this invocation: a silent successor must still stop a predecessor's
                            // still-buffered answer when it takes ownership (reviewer 4356625394).
                            if (audioPlayed) {
                                audioPlayer?.stop()
                            }
                            restoreTransientAudioState(privacyInvalidatedSince(privacyClosuresAtPause))
                            activeTurnId = 0
                            activeTurn = null
                        }
                        // THE RECORD-LIFETIME RULE (reviewer, task81): this sink owns a cloud
                        // turn's end. The engine handed the record off at dispatch without
                        // publishing — publishing there would have unregistered the id before
                        // CloudRequestSent and FirstAudible were marked. Finish and publish HERE,
                        // non-cancellable, for every exit path.
                        au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.finishFor(
                            myTimingRequestId,
                            cancelled = endReason == Reason.TurnCancelled || myJob?.isCancelled == true,
                            failed = endReason == Reason.TurnFailed,
                        )
                    }
                    // A TURN THAT CARRIED A PENDING CONFIRMATION AND ENDED WITHOUT A MATCHING
                    // RESOLUTION CANCELS IT AND EXECUTES NOTHING (cloud-assistant.md), including
                    // when it ended in error or cancellation. Matching the exact record the turn
                    // named means a late exit cannot cancel a successor's confirmation. A
                    // resolution that NAMED THE CARRIED RECORD has already taken or kept its own
                    // outcome, so only the unmatched case cancels here — a resolution for another
                    // (stale) id resolves nothing of this turn's.
                    carriedPendingConfirmation?.let { carried ->
                        if (!pendingResolutionMatchedCarried) {
                            pendingConfirmations.cancelIfMatching(carried.pendingId)
                        }
                    }
                    // A CONFIRMATION THIS TURN BEGAN IS ONLY LIVE IF THE LISTENER HEARD ITS
                    // READ-BACK: when the read-back was NOT this turn's feedback (an error terminal,
                    // an early close, a cancelled or interrupted turn, local playback failure, or a
                    // resolution that won), the record is cancelled — a later "yes" must never send
                    // a message nobody was asked about (voice-intents.md > feedback).
                    begunPendingConfirmationId?.let { begun ->
                        if (outcome !== pendingConfirmationFeedback) {
                            pendingConfirmations.cancelIfMatching(begun)
                        }
                    }
                }
            } finally {
                Trace.record(
                    Event(
                        Kind.Turn,
                        if (myJob?.isCancelled == true) Reason.TurnCancelled else endReason,
                        Source.Cloud,
                        generation = originForAdmission,
                        owner = myId,
                    ),
                )
                graceHold?.let { hold ->
                    // THE OUTPUT-HOLD HANDOFF (spec ruling 7a6a62e3): when this turn WILL speak
                    // locally, its hold transfers to the renderer path — sink return is not the
                    // output boundary, and releasing here would unhold the window WHILE the refusal
                    // is still being spoken. The renderer's output terminal (completed playback,
                    // failure, or clear) releases it exactly once. Everything else — cancellation,
                    // failure (no feedback will be rendered), or silent feedback — releases here at
                    // terminal turn completion.
                    // A terminal ERROR can still SPEAK (the localized refusal): TurnFailed with
                    // spoken feedback renders output, so it transfers too. Only CANCELLATION (no
                    // feedback will be rendered) or non-spoken feedback releases here.
                    val willSpeak = endReason != Reason.TurnCancelled &&
                        outcome?.let { it is VoiceResponse.Spoken || it is VoiceResponse.Combined } == true
                    if (willSpeak) {
                        diagnosticRequestId?.let { requestId -> gracePeriodSignal.transferHoldToOutput(requestId, hold) } ?: gracePeriodSignal.finishCloudTurn(hold, cancelled = true)
                    } else {
                        gracePeriodSignal.finishCloudTurn(hold, cancelled = endReason == Reason.TurnCancelled || myJob?.isCancelled == true)
                    }
                }
            }
        }
        // Feedback selection/return boundary: the sink's chosen feedback is about to be
        // returned to the caller. This is NOT the renderer's submit/start/drop observation —
        // that lives in the actual TTS/earcon player that receives this result.
        val finalFeedback = outcome ?: VoiceResponse.Silent
        val selectedKind = when (finalFeedback) {
            is VoiceResponse.Spoken -> "spoken_selected"
            is VoiceResponse.Earcon -> "earcon_selected"
            is VoiceResponse.Silent -> "silent_selected"
            else -> null
        }
        if (selectedKind != null) {
            Trace.record(Event(Kind.Turn, Reason.TurnFeedbackSelected, Source.Cloud, generation = diagnosticOrigin, owner = myId, requestId = diagnosticRequestId, feedbackKind = selectedKind))
        }
        // This turn is done: a later audible is not its first audible. Clear only when THIS
        // turn still owns the field — a successor may already have replaced it.
        activeTimingRequestId.compareAndSet(myTimingRequestId, null)
        return CloudTurnResult(
            feedback = finalFeedback,
            // THE TURN'S OWN ACCUMULATED OUTCOME, not a fresh None. Hardcoding None here DISCARDED
            // everything `noteOutcome` accumulated: the request-owned result reported "no action" for a
            // turn whose action was confirmed, and -- worse -- reported the same for one whose outcome
            // could not be established, which is exactly the distinction the three-valued type exists to
            // carry out of the sink.
            action = outcomeOfTurn(actionOutcome),
            // A LOCAL PLAYBACK FAILURE IS NOT SUCCESS: the server may have
            // completed its turn, but the user did not hear it. Recognition must require actual
            // delivery, not just a server-side terminal.
            succeeded = sawDoneCompleted && !refusedTerminal && !localPlaybackFailed && endReason == Reason.TurnEnded,
        )
    }

    /**
     * The turn's accumulated outcome, in the form a caller outside this class can consume.
     *
     * The mapping lives in ONE place so no call site can drift from it -- and so the accumulated value
     * cannot be silently replaced by a constant on the way out.
     */
    private fun outcomeOfTurn(outcome: ActionOutcome): CloudRouteActionOutcome = when (outcome) {
        ActionOutcome.None -> CloudRouteActionOutcome.None
        ActionOutcome.Unknown -> CloudRouteActionOutcome.Unknown
        ActionOutcome.Confirmed -> CloudRouteActionOutcome.Confirmed
    }

    private fun openRoute(turn: CloudRouteTurn): Flow<CloudRouteEvent> {
        // The report this turn's auth frame carries, noted at build. It is removed from the
        // pending store only when the transport ACCEPTS the send — a rejected or failed send has
        // reported nothing, and the report stays pending for the next turn.
        val authFrameReport = java.util.concurrent.atomic.AtomicReference<au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnFrame.InterruptReport?>(null)
        // Production runs over the WebSocket only (cloud-assistant.md, owner's ruling): a refused
        // upgrade fails the turn visibly rather than falling back, so a completed turn is evidence
        // the negotiated path served it. The choice lives in one place rather than beside a second
        // path — there is no second path to be beside.
        val transportObserver = object : au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransportObserver {
            override fun onAuthResolved(
                requestId: String,
                outcome: au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransportObserver.AuthOutcome,
            ) {
                Trace.record(Event(Kind.Turn, Reason.TurnAuthResolved, Source.Cloud, requestId = requestId, errorCode = outcome.name))
                au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.markFor(requestId, au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.Stage.AuthResolved, au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.clockNanos())
            }
            override fun onSocketOpened(requestId: String) {
                Trace.record(Event(Kind.Turn, Reason.TurnSocketOpened, Source.Cloud, requestId = requestId))
            }
            override fun onSendAttempted(requestId: String) {
                Trace.record(Event(Kind.Turn, Reason.TurnSocketSendComplete, Source.Cloud, requestId = requestId, errorCode = "SEND_ATTEMPTED"))
                // The auth frame leaving for the wire is the cloud-request stage the timing table
                // names. The engine registered this turn's record under this id.
                au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.markFor(
                    requestId,
                    au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.Stage.CloudRequestSent,
                    au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.TurnTimingRecord.clockNanos(),
                )
            }
            override fun onSendResult(
                requestId: String,
                outcome: au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransportObserver.SendOutcome,
            ) {
                Trace.record(Event(Kind.Turn, Reason.TurnSocketSendComplete, Source.Cloud, requestId = requestId, errorCode = outcome.name))
                if (outcome == au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransportObserver.SendOutcome.ACCEPTED) {
                    // The send is accepted: the report this frame carried is REPORTED. Remove it
                    // by VALUE, so a newer report recorded for the same conversation after this
                    // frame was built survives for the turn after this one.
                    authFrameReport.get()?.let { report ->
                        pendingInterrupts.remove(turn.conversationId, report)
                        authFrameReport.set(null)
                    }
                }
            }
            override fun onTerminalReceived(
                requestId: String,
                origin: au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransportObserver.TerminalOrigin,
                errorCode: String?,
            ) {
                val boundedCode = when {
                    errorCode == null -> null

                    isPersistableErrorCode(errorCode) -> errorCode

                    // A parse failure carries the frame's type token from the transport, which
                    // bounds it to the protocol vocabulary before this sees it (the transport
                    // passes CloudRouteEvents.typeOf output and nothing else on this origin).
                    origin == au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransportObserver.TerminalOrigin.LOCAL_PARSE_ERROR &&
                        errorCode in PERSISTABLE_PARSE_TYPES -> errorCode

                    else -> "unknown"
                }
                Trace.record(Event(Kind.Turn, Reason.TurnTerminalReceived, Source.Cloud, requestId = requestId, errorCode = boundedCode, terminalOrigin = origin.name))
            }
            override fun onConnectionEnded(
                requestId: String,
                stillNeeded: Boolean,
                detail: au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnTransportObserver.SocketEndDetail,
            ) {
                // The WHY of a socket end, persisted. Codes and categories only — never a peer's
                // close reason nor an exception message, which can carry peer text or local
                // paths into a support bundle. Phase, then the code that applies (HTTP status or
                // WebSocket close), then the bounded exception category, then the measured
                // durations, separated by a delimiter none of those values can contain.
                val endCode = buildString {
                    append(detail.phase.name)
                    append('|')
                    append(detail.httpResponseCode?.let { "http$it" } ?: detail.wsCloseCode?.let { "close$it" } ?: "nocode")
                    append('|')
                    append(detail.exceptionCategory?.name ?: "noexception")
                    append('|')
                    append(detail.openToLastFrameMs?.let { "${it}ms" } ?: "noframe")
                    append('|')
                    append(detail.openToEndMs?.let { "${it}ms" } ?: "noopen")
                }
                if (stillNeeded) {
                    Trace.record(Event(Kind.Turn, Reason.TurnConnectionFailed, Source.Cloud, requestId = requestId, errorCode = endCode, terminalOrigin = "LOCAL_CONNECTION_FAILED"))
                } else {
                    Trace.record(Event(Kind.Turn, Reason.TurnSocketClosedAfterEnd, Source.Cloud, requestId = requestId, errorCode = endCode, terminalOrigin = "LOCAL_TEARDOWN"))
                }
            }
            override fun onConnectionFailed(requestId: String, stillNeeded: Boolean) {
                // A socket close is labelled by what the turn still needed from it. While the turn
                // is waiting for its answer, a dead socket IS a connection failure. Once the
                // terminal has arrived or the exchange has been cancelled, the turn is done with
                // the socket and this close is its teardown — reporting that as a connection
                // failure says a finished turn failed to connect.
                if (stillNeeded) {
                    Trace.record(Event(Kind.Turn, Reason.TurnConnectionFailed, Source.Cloud, requestId = requestId, terminalOrigin = "LOCAL_CONNECTION_FAILED"))
                } else {
                    Trace.record(Event(Kind.Turn, Reason.TurnSocketClosedAfterEnd, Source.Cloud, requestId = requestId, terminalOrigin = "LOCAL_TEARDOWN"))
                }
            }
        }
        // The transport is built HERE, and held for the turn's lifetime: a genuine speech onset
        // during playback sends the interrupt frame through [activeTransport]'s live socket, and
        // the exchange's completion clears it, moving later onsets to the pending-report path.
        val transport = transportFactory?.invoke(resolveBaseUrl(), CloudTurnRoute.defaultOkHttpClient(), transportObserver)
            ?: au.com.shiftyjelly.pocketcasts.repositories.cloud.WebSocketCloudTurnTransport(
                resolveBaseUrl(),
                okHttpClient ?: CloudTurnRoute.defaultOkHttpClient(),
                transportObserver,
                onTermsOutdated,
            )
        activeTransport.set(transport)
        transportByRequestId[turn.requestId] = transport
        return CloudTurnRoute(
            resolveBaseUrl(),
            tokenProvider,
            okHttpClient = okHttpClient ?: CloudTurnRoute.defaultOkHttpClient(),
            transport = transport,
            observer = transportObserver,
            earlyConnections = earlyConnectionOpener,
            // Path 2 of the interruption contract: answers interrupted after their sockets closed
            // ride this turn's auth frame, and only this conversation's — anything keyed to a
            // conversation the user has moved on from is dropped here as abandoned.
            // Supplied as a PROVIDER, read when the route builds the auth frame — after its
            // fail-closed token check. It PEEKS: the report is cleared only when the send is
            // ACCEPTED ([onSendResult] above), so a fail-closed turn, a rejected send or a
            // connection loss all leave the report pending, and a report recorded after this
            // frame was built survives the value-keyed clear.
            pendingInterrupts = {
                peekPendingInterrupts(turn.conversationId).also { authFrameReport.set(it) }
            },
        ).route(turn)
            .onCompletion {
                transportByRequestId.remove(turn.requestId)
                activeTransport.compareAndSet(transport, null)
                // If THIS turn was the one interrupted on its live socket, its exchange has now
                // ended. A terminal `done` settles it (a racing completed `done` counts too);
                // anything else — an `error` terminal, a lost transport — does not, and a
                // waiting successor is discarded rather than dispatched unacknowledged.
                // If the exchange ended WITHOUT a terminal — a lost transport — the turn can
                // never settle: fail the held obligation so a waiting successor is discarded
                // rather than dispatched unacknowledged. The obligation persists for a follow-up
                // that has not arrived yet; a terminal-completed settlement makes this a no-op.
                turnMutex.withLock {
                    val held = interruptSettlement
                    if (held?.requestId == turn.requestId) {
                        held.outcome.complete(SettlementOutcome.FAILED)
                    }
                }
            }
    }

    /**
     * Takes the pending interruption report for [conversationId], dropping every other
     * conversation's: a turn that opens or resumes a DIFFERENT conversation is the act of
     * abandoning the one the report belongs to, and a report must not haunt a conversation the
     * user has left. Resuming the SAME conversation keeps its report — including across any
     * number of locally handled requests in between, which never reach this sink.
     */
    private fun peekPendingInterrupts(conversationId: String): au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnFrame.InterruptReport? {
        // Not the isolation mechanism — take-by-id below already scopes the report to its own
        // conversation, and admission never mints the same id twice, so a foreign report can
        // never reach another turn's frame. This bound keeps the map from growing without end
        // across abandoned conversations in a long session.
        pendingInterrupts.keys.retainAll { it == conversationId }
        // PEEK, not remove: removal happens by value when the transport accepts the send.
        return pendingInterrupts[conversationId]
    }

    /**
     * Resolves the settlement obligation for the interrupted turn [requestId] and records WHO
     * reports its failure, in ONE lock hold with the completion — the claim is atomic, so the
     * gate (which registers itself and reads the claim under the same lock) can never see both
     * sides report. When [handToSuccessor] and a successor is waiting, the gate's earcon is the
     * report and this turn stays silent; otherwise this turn renders and the gate goes silent.
     * When this turn no longer holds the obligation (a successor consumed it, or a refusal
     * recorded the report), the claim recorded earlier decides — an already-reported failure
     * never reports twice.
     */
    private suspend fun settleInterruptedTurn(requestId: String, outcome: SettlementOutcome, conversationId: String, handToSuccessor: Boolean): kotlin.Pair<FailureClaim, Boolean> {
        return turnMutex.withLock {
            val held = interruptSettlement
            if (held?.requestId == requestId) {
                // The obligation is NOT cleared here: it persists until a follow-up turn
                // consumes it, so a failure that lands before any successor started still
                // gates the later one. A double terminal completes an already-resolved
                // deferred, which is a no-op.
                if (held.failureClaim != FailureClaim.NONE) {
                    // A refusal (or an earlier terminal of this turn) already recorded the
                    // report on this settlement: the claim is KEPT, the failure is already
                    // reported, and this terminal never reports a second time.
                    held.outcome.complete(outcome)
                    return@withLock held.failureClaim to true
                }
                if (outcome == SettlementOutcome.FAILED) {
                    // ANY error terminal drops the pending correction (final rule): the client
                    // cannot tell whether the exchange was stored, so the report is stale —
                    // `connection_lost` included. Only a genuine refusal keeps its report.
                    pendingInterrupts.remove(conversationId)
                    // The failure's render time is THIS monotonic clock reading: the tail
                    // comparison is onset-versus-render, so the interrupted turn's own speech
                    // (earlier) and the interrupting speech (at or before now) both discard.
                    held.failureAtMs = onsetClockNowMs()
                    held.failureClaim = if (handToSuccessor && held.successorWaiting) FailureClaim.BY_SUCCESSOR else FailureClaim.BY_TERMINAL
                    lastFailureClaim = requestId to held.failureClaim
                }
                // The deferred completes LAST: claim and render time are recorded above under
                // this same lock the gate reads them with, so a gate resumed on another
                // dispatcher can never see a completed outcome with no claim recorded yet.
                held.outcome.complete(outcome)
                held.failureClaim to false
            } else {
                val prior = lastFailureClaim?.takeIf { it.first == requestId }?.second
                (prior ?: FailureClaim.NONE) to (prior != null)
            }
        }
    }

    override suspend fun claimHandedOverHold(captureId: java.util.UUID?): Boolean = turnMutex.withLock {
        if (handover !is HandoverState.Waiting) {
            false
        } else {
            // THE DISPATCH OWNS THE HOLD FROM THIS MOMENT (voice-intents.md, "A barge-in takes
            // over the hold"): a release for the retained capture that arrives while the dispatch
            // is still in flight cannot hand the player back mid-answer. The NEXT REGISTRATION
            // adopts the claim, and only that turn's exits release it or commit it.
            handover = HandoverState.Claimed(captureId)
            true
        }
    }

    override suspend fun releaseUnclaimedHandover(captureId: java.util.UUID?) {
        turnMutex.withLock {
            // THE CLAIM'S LAST CHANCE (voice-intents.md, "A barge-in takes over the hold"): the
            // engine calls this when the claimed capture's invocation ENDS. If a turn registered,
            // the claim is Owned and this is a no-op -- that turn's exits rule. If the dispatch was
            // refused BEFORE registration (prepare refused, claim refused, superseded), the claim
            // is still Claimed and THIS releases it: no refusal can strand the episode paused.
            val ho = handover
            if (ho !is HandoverState.Claimed || ho.captureId != captureId) return@withLock
            handover = null
            restoreTransientAudioState(privacyInvalidatedSince(privacyClosuresAtPause))
        }
    }

    override suspend fun releaseHandedOverHold(captureId: java.util.UUID?) {
        turnMutex.withLock {
            // OWNER-CHECK BY ID: only the WAITING hold THIS capture handed over is its release's
            // to free. A CLAIMED hold belongs to its dispatch (the engine's gated claim passed
            // the capture id), and an OWNED hold belongs to its turn -- the engine's release for
            // the retained capture must not hand the player back while a dispatch is in flight
            // or a turn owns it -- and a WAITING hold for a DIFFERENT capture (an old session's
            // late release against a new session's onset) must not free it either.
            val ho = handover
            if (ho !is HandoverState.Waiting || ho.captureId != captureId) return@withLock
            handover = null
            restoreTransientAudioState(privacyInvalidatedSince(privacyClosuresAtPause))
        }
    }

    override suspend fun stopForSpeechOnset(captureId: java.util.UUID?): Boolean {
        val player = audioPlayer ?: return false
        return turnMutex.withLock {
            // The sink decides, not the engine: only an answer actually playing is barge-in.
            if (!player.isPlaying) return@withLock false
            val requestId = playingRequestId ?: return@withLock false
            val conversationId = playingConversationId
            val positionMs = player.playbackPositionMs()
            player.stopForSpeechInterruption()
            // THE HANDOVER HAPPENS AT THE INTERRUPT -- but only of a hold that EXISTS: if the
            // episode was already paused before the question, there is no hold to hand over,
            // and a stale flag here would make a later turn's restore skip a hold it owns
            // (the episode would stay paused for good). Clearing also lives in
            // releaseAutoPause(), the one place every hold ends.
            if (playerAutoPaused) handover = HandoverState.Waiting(captureId)
            playingRequestId = null
            playingConversationId = null
            // Frames still in flight for this turn must not restart the silenced answer.
            bargeInStoppedRequestId = requestId
            val transport = activeTransport.get()
            val sentLive = transport != null && transport.sendInterrupt(requestId, positionMs)
            if (sentLive) {
                // The turn still owes the server its terminal (`done`/`interrupted`). Hold that
                // obligation where the next cloud turn can wait on its OUTCOME: registering a
                // successor cancels this turn, and cancelling closes the socket before the
                // acknowledgement.
                interruptSettlement = InterruptSettlement(requestId)
                // The contract keeps the pending correction even after a live settlement: the
                // report annotates already-settled history before the next turn's model input.
                if (conversationId != null) {
                    pendingInterrupts[conversationId] = au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnFrame.InterruptReport(requestId, positionMs)
                }
                Timber.i("[CloudRoute] answer %.8s interrupted by speech onset at %d ms (live socket)", requestId, positionMs ?: -1L)
            } else if (transport == null) {
                // Path 2: the turn's socket is already gone (typically `done` arrived while
                // buffered audio still played). The report rides the next cloud turn's auth
                // frame in the same conversation.
                if (conversationId != null) {
                    pendingInterrupts[conversationId] = au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnFrame.InterruptReport(requestId, positionMs)
                    Timber.i("[CloudRoute] answer %.8s interrupted by speech onset at %d ms (report pending on conversation %.8s)", requestId, positionMs ?: -1L, conversationId)
                } else {
                    Timber.i("[CloudRoute] answer %.8s interrupted by speech onset; no conversation to report against", requestId)
                }
            } else {
                // The live socket REFUSED the interrupt before any terminal acknowledgement:
                // never a settlement. Hold a failed settlement so a successor follow-up is
                // discarded (a generic local failure, never an unacknowledged dispatch), keep
                // the pending report for a later explicit user request, and the exchange
                // teardown terminates the transport.
                val refused = InterruptSettlement(requestId)
                interruptSettlement = refused
                refused.outcome.complete(SettlementOutcome.FAILED)
                // The discard's earcon IS the report (ONE FAILURE PER INTERRUPT): recorded on
                // the HELD settlement too, so a terminal that lands before a successor consumed
                // the obligation keeps the refusal's claim instead of overwriting it, and the
                // gate reports only if nothing beat it to the earcon.
                refused.failureClaim = FailureClaim.REFUSED
                lastFailureClaim = requestId to FailureClaim.REFUSED
                if (conversationId != null) {
                    pendingInterrupts[conversationId] = au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTurnFrame.InterruptReport(requestId, positionMs)
                }
                transport.terminate()
                Timber.w("[CloudRoute] interrupt for %.8s refused on the live socket; holding a failed settlement", requestId)
            }
            true
        }
    }

    /**
     * The app's UI language as the server's rule expects it: the primary subtag, or null when the
     * locale cannot supply one.
     *
     * Only the subtag, because that is what the server decides on -- it lowercases and matches the
     * primary subtag against its supported set, so a region (`zh-CN`) would be a claim this client
     * cannot support. Null rather than an empty or invented tag when the locale has none: absence is
     * a fact the server handles (it falls through to English), while a made-up tag is a wrong claim.
     */
    private fun uiLanguageForWire(): String? = currentLocale().language.lowercase().takeIf { it.isNotBlank() }

    /**
     * A cloud-bound reply REFUSED BEFORE A TURN EXISTS (signed out, no base URL, no admitted
     * identity): the reply cannot reach the cloud coordinator, so the pending confirmation is
     * cancelled and nothing executes (voice-intents.md > Multi-turn and Confirmation). A turn that
     * was built cancels the record it carried on its own exit; these refusals never build one, so
     * the cancel happens here — and only when this refusal WAS the reply path, never touching a
     * record a different dispatch has already replaced.
     */
    private fun cancelPendingBecauseReplyNeverDispatched(reason: String, pendingId: String?) {
        if (pendingId != null && pendingConfirmations.cancelIfMatching(pendingId) != null) {
            Timber.i("[CloudRoute] reply refused before a turn (%s); pending confirmation cancelled", reason)
        }
    }

    /**
     * The app-owned confirmation a turn carries, when one is live: `{pending_id, operation,
     * {tool, action, arguments}, question}` (cloud-assistant.md > Turn control fields). Null when
     * none is pending, and then the field is omitted from the frame.
     */
    private fun pendingConfirmationForWire(): CloudPendingConfirmation? = pendingConfirmations.current()?.let { pending ->
        CloudPendingConfirmation(
            pendingId = pending.pendingId,
            operation = CloudPendingOperation(
                tool = pending.tool,
                action = pending.action,
                arguments = pending.arguments,
            ),
            question = pending.question,
        )
    }

    private fun buildRouteContext(context: PlaybackContext): CloudRouteContext {
        // The saved positions are requested FOR THIS EPISODE: a position recorded while another
        // episode played describes that episode, and sending it here would name a reference in a
        // recording the turn is not about.
        val state = cloudPlaybackContextState.snapshot(context.episodeId)
        val episodeId = context.episodeId?.takeIf { it.isNotEmpty() }
        // THE NO-EPISODE RULE IS APPLIED HERE, LAST, after every source of enrichment. The saved state
        // holds reference positions accumulated while an episode WAS playing; merging them into a turn
        // that has no episode sends positions belonging to a recording the turn is not about, and the
        // server rejects playback positions without an episode. Applying the rule at the provider alone
        // would not hold, because the enrichment below reintroduces them.
        val hasEpisode = episodeId != null
        return CloudRouteContext(
            // NO CLIENT CONVERSATION HISTORY ON A CLOUD FRAME. The owning spec forbids
            // `context.recent_conversation` here and requires a wire omission assertion: the Worker
            // owns cloud conversation history, so sending our own would duplicate it and let a
            // client-side copy diverge from the conversation the server is actually maintaining.
            // Conversation IDENTITY replaces it -- the turn says WHICH conversation it belongs to
            // rather than re-sending what it thinks was said.
            // An absent episode stays absent: no substitution, and no empty string that would claim
            // a subject this turn does not have.
            episodeId = episodeId,
            podcastId = context.podcastId?.takeIf { it.isNotEmpty() },
            // Every playback position is omitted without an episode -- reference, client, recent and
            // previous alike. They are positions IN an episode; without one there is nothing they can
            // be positions in, and a saved value describes the episode it was saved from.
            referencePositionMs = context.referencePositionMs.takeIf { hasEpisode },
            clientPositionMs = context.clientPositionMs.takeIf { hasEpisode },
            recentReferencePositions = if (hasEpisode) {
                context.recentReferencePositions.ifEmpty { state.recentReferencePositions }
            } else {
                emptyList()
            },
            previousReferencePositionMs = if (hasEpisode) {
                context.previousReferencePositionMs ?: state.previousReferencePositionMs
            } else {
                null
            },
        )
    }

    /**
     * A line AND the language it was resolved in, so fallbacks stay COHERENT: unknown/unsupported
     * language or missing resources yield the default line with "en" — never one language's text
     * paired with another's voice.
     */
    private fun resolveLocalizedLine(key: String, language: String?, params: Map<String, String> = emptyMap()): ResolvedSpokenLine = templateResolver.resolveLocalized(key, language, params)

    /**
     * Whether a privacy closure happened after the turn took its pause obligation. A live flag cannot
     * answer this: a later wake clears it while this turn is still suspended.
     */
    private fun privacyInvalidatedSince(atPause: Long?): Boolean = atPause != null && privacyClosureCount() != atPause

    /**
     * Give the player back: stamp the release, then clear the obligation. EVERY path that ends the
     * sink's pause goes through this -- the turn's normal restore, a server pause action that hands
     * the player to the user, a server resume that ends a hold from here -- so a pending correction's
     * stamp can never be skipped by a later clear. The stamp precedes the clear under the caller's
     * turn mutex: a poll sees "held" (no cap check) or "released at T", never the in-between.
     */
    private fun releaseAutoPause() {
        pauseReleasedAtMs = elapsedNowMs()
        playerAutoPaused = false
        heldEpisodeId = null
        // EVERY hold ends here: a handover marker that outlived its hold would make a later
        // turn's restore skip the release of a hold that turn legitimately owns.
        handover = null
        serverPausedOverHold = false
    }

    /** Owner-only: resume the player if this turn chain auto-paused it. */
    private suspend fun restoreTransientAudioState(privacyInvalidated: Boolean) {
        if (!playerAutoPaused) return
        if (handover != null) {
            // A handover exists (waiting, claimed, or owned by another turn): THIS exit releases
            // nothing. The hold stays alive, so its owner's commitment takes it over instead of
            // pausing again.
            Timber.i("[VoicePipeline] cloud turn interrupted; hold handed to the retained utterance")
            return
        }
        // THE EPISODE IS READ BEFORE THE HOLD IS RELEASED: releasing clears the binding, and the
        // resume must still be aimed at what the hold paused.
        val resumeEpisode = heldEpisodeId
        if (serverPausedOverHold) {
            // The SERVER asked for this pause: ending the turn must not undo it. Drop the hold
            // without resuming (and without stamping a release -- playback did not restart).
            serverPausedOverHold = false
            playerAutoPaused = false
            heldEpisodeId = null
            handover = null
            return
        }
        releaseAutoPause()
        // The turn is a long suspension, and playback can move underneath it.
        // Ownership is a question about commands, not state: a user who pressed
        // pause leaves the player in the same state the turn left it, so only a
        // command revision can tell their action from nobody acting.
        //
        // `privacyInvalidated` is this turn's own latch, not the live flag: a later wake clears the
        // flag, and in the interval before its turn registers ownership is still this turn's, so the
        // live flag would re-authorise a restore the user's privacy action ended.
        if (privacyInvalidated) {
            Timber.i("[VoicePipeline] cloud turn left playback alone (privacy closed)")
            return
        }
        if (playbackCommandRevision() != pauseCommandRevision) {
            Timber.i("[VoicePipeline] cloud turn left playback alone (someone else acted)")
            return
        }
        if (isHostPlaying()) {
            Timber.i("[VoicePipeline] cloud turn left playback alone (host is playing again)")
            return
        }
        // THE RESUME IS BOUND TO THE EPISODE THE HOLD PAUSED. The selection can move while the
        // answer plays; resuming whatever is selected now would start audio the user never asked
        // for under this answer. A change to another episode therefore ends the hold as a no-op
        // (voice-intents.md, "A barge-in takes over the hold"): the resume call itself refuses the moved selection.
        playbackSink.resume(resumeEpisode)
        Timber.i("[VoicePipeline] cloud turn restored playback (resumed what it paused)")
    }

    /**
     * `feedback.send {message}` is an app-confirmed operation (voice-intents.md > feedback,
     * Multi-Turn and Confirmation): the app never executes it on arrival. It plays the
     * CONFIRM_REQUIRED earcon, begins a pending confirmation for the EXACT operation and its
     * arguments, and speaks its own read-back question. The result is the `Combined` feedback
     * the turn speaks in place of silence.
     *
     * The message is the listener's own words: it is never logged — only the reason tokens below
     * (fixed strings) reach the trace, and no Timber line carries the params.
     */
    private fun beginFeedbackConfirmation(
        action: String,
        params: Map<String, Any?>,
        myId: Long,
        requestId: String?,
        origin: Long?,
        sourceLanguage: String?,
        confirmationLanguage: String?,
        onPendingConfirmation: ((VoiceResponse, pendingId: String) -> Unit)?,
    ): ActionOutcome {
        if (action != "send") {
            Trace.record(Event(Kind.Turn, Reason.ActionRefused, Source.Cloud, generation = origin, owner = myId, requestId = requestId, feedbackKind = "unsupported_action"))
            return ActionOutcome.None
        }
        val message = (params["message"] as? String)?.takeIf { it.isNotBlank() }
        if (message == null) {
            Trace.record(Event(Kind.Turn, Reason.ActionRefused, Source.Cloud, generation = origin, owner = myId, requestId = requestId, feedbackKind = "missing_message"))
            return ActionOutcome.None
        }
        // The read-back is the app's own line, spoken in the APP language (voice-intents.md >
        // feedback) — the turn's uiLanguage, falling back to the utterance's. `{message}` is
        // filled with the listener's text, verbatim, through the one templating path.
        val resolved = resolveLocalizedLine(KEY_FEEDBACK_READBACK, confirmationLanguage, mapOf("message" to message))
        val readback = resolved.text
        if (readback.isBlank()) {
            Trace.record(Event(Kind.Turn, Reason.ActionRefused, Source.Cloud, generation = origin, owner = myId, requestId = requestId, feedbackKind = "readback_unavailable"))
            return ActionOutcome.None
        }
        // BEGIN the pending confirmation with the EXACT operation and arguments. A generic "yes"
        // is not a standalone destructive call: it resolves to this record or to nothing.
        val begun = pendingConfirmations.begin(
            tool = "feedback",
            action = "send",
            arguments = mapOf("message" to message),
            question = readback,
            languageTag = resolved.languageTag,
            sourceLanguage = sourceLanguage,
        )
        Trace.record(Event(Kind.Turn, Reason.ActionReceived, Source.Cloud, generation = origin, owner = myId, requestId = requestId, feedbackKind = "feedback/confirm_required"))
        // `redactText`: the read-back carries the user's own words, so the debug description
        // keeps only its length and digest (voice-intents.md > feedback: never logged).
        onPendingConfirmation?.invoke(
            VoiceResponse.Combined(
                EarconId.CONFIRM_REQUIRED,
                readback,
                resolved.languageTag,
                redactText = true,
                pendingConfirmationId = begun.pendingId,
            ),
            begun.pendingId,
        )
        // NOT performed: nothing ran. The turn's outcome is the read-back above, not an action.
        return ActionOutcome.None
    }

    /**
     * Executes the confirmed operation through the record's OWN arguments — never a re-derived
     * value. Only `feedback.send` exists today; anything else executes nothing (and its pending
     * record is already taken, so it cannot later run).
     *
     * The report is the form's: [FeedbackSender] attaches the redacted log, tags it
     * `source: voice_feedback` instead of `help_feedback`; a refused report is not retried and the
     * message is not kept. The result line is spoken in the language the read-back was spoken in.
     */
    private fun executeConfirmedOperation(confirmed: PendingConfirmation): VoiceResponse {
        val language = confirmed.languageTag
        if (confirmed.tool != "feedback" || confirmed.action != "send") {
            Timber.w("[CloudRoute] confirmed operation is not supported; nothing executed")
            return VoiceResponse.Silent
        }
        val message = (confirmed.arguments["message"] as? String)?.takeIf { it.isNotBlank() }
        if (message == null) {
            Timber.w("[CloudRoute] confirmed feedback has no message; nothing sent")
            return spokenFeedbackResult(KEY_FEEDBACK_FAILED, language)
        }
        val sender = feedbackSender?.invoke()
        val result = try {
            sender?.send(message, FeedbackSender.SOURCE_VOICE_FEEDBACK)
        } catch (t: Throwable) {
            Timber.w(t, "[CloudRoute] voice feedback send threw; nothing was retried")
            null
        }
        // THE TRACE MUST ANSWER "DID THE SEND RUN" WITHOUT SENTRY (#core:#229): the accepted
        // line is the only place the app can say the SDK took the report; refused/null covers
        // the SDK-off and no-sender cases Merlin's staging session left ambiguous.
        Timber.i(
            "[CloudRoute] voice feedback send result=%s messageChars=%d pendingId=%s",
            when (result) {
                FeedbackSendResult.ACCEPTED -> "accepted"
                FeedbackSendResult.REFUSED -> "refused"
                null -> "no_sender"
            },
            message.length,
            confirmed.pendingId,
        )
        return when (result) {
            FeedbackSendResult.ACCEPTED -> spokenFeedbackResult(KEY_FEEDBACK_SENT, language)
            FeedbackSendResult.REFUSED, null -> spokenFeedbackResult(KEY_FEEDBACK_FAILED, language)
        }
    }

    private fun spokenFeedbackResult(key: String, language: String?): VoiceResponse {
        val resolved = resolveLocalizedLine(key, language)
        return if (resolved.text.isBlank()) VoiceResponse.Earcon(EarconId.ERROR) else VoiceResponse.Spoken(resolved.text, resolved.languageTag)
    }

    /** Returns true only when an action was actually performed: an ignored action is not a delivery. */
    private suspend fun executeAction(
        tool: String,
        action: String,
        params: Map<String, Any?>,
        myId: Long,
        plannedEpisodeId: String?,
        requestId: String? = null,
        origin: Long? = null,
        /** The utterance's language, kept on the pending record. */
        sourceLanguage: String? = null,
        /**
         * The language of the app's own confirmation read-back: the APP language
         * (voice-intents.md > feedback), the turn's uiLanguage, falling back to the utterance's.
         */
        confirmationLanguage: String? = null,
        /** Receives the earcon + read-back and the begun pending_id when this action begins a pending confirmation. */
        onPendingConfirmation: ((VoiceResponse, pendingId: String) -> Unit)? = null,
    ): ActionOutcome {
        // A refusal is a DECISION the support log must be able to name: every
        // guard below traces its own reason token before returning. A silent
        // ActionOutcome.None reads in the server's record as a delivered
        // action nobody executed -- the exact failure the seek retests hit.
        fun refused(reason: String): ActionOutcome {
            Trace.record(
                Event(
                    Kind.Turn,
                    Reason.ActionRefused,
                    Source.Cloud,
                    generation = origin,
                    owner = myId,
                    requestId = requestId,
                    feedbackKind = reason,
                ),
            )
            return ActionOutcome.None
        }
        if (tool == "feedback") return beginFeedbackConfirmation(action, params, myId, requestId, origin, sourceLanguage, confirmationLanguage, onPendingConfirmation)
        if (tool != "playback") return refused("unknown_tool")

        // AN ACTION BELONGS TO THE EPISODE IT WAS PLANNED AGAINST. Turn ownership is not enough:
        // selecting another episode opens NO new cloud turn, so `activeTurnId` still names this one and
        // its ownership guard does not fire -- while every playback verb addresses "whatever is playing",
        // which is now the other episode. A seek computed for A then lands in B at a position that means
        // nothing there, and an equivalent skip appends history to the wrong recording.
        //
        // THE EPISODE THE ACTION WAS PLANNED FOR travels WITH the mutation rather than being compared
        // here. A check at this point cannot hold: the selection can change between it and the seek, and
        // [turnMutex] only serializes THIS turn's operations -- it cannot exclude a change made anywhere
        // else in the app. So the binding is passed down and validated by the owner of what is playing,
        // as part of the same operation. Episode-independent operations pass null and are unaffected.
        val turnEpisodeId = plannedEpisodeId?.takeIf { it.isNotEmpty() }

        // Player-state changes are serialized with ownership: a superseded
        // turn must not seek/resume/pause the player its successor now owns.
        return turnMutex.withLock {
            if (activeTurnId != myId) return@withLock refused("stale_turn")
            when (action) {
                "seek_to" -> {
                    // The two forms are MUTUALLY EXCLUSIVE, not ordered: `position_seconds` is sink
                    // time ("Ordinary seek_to.position_seconds already uses sink seconds") while
                    // `reference_position_ms` is reference time needing the fingerprint mapping.
                    // Trying one and then the other expresses precedence where the contract requires
                    // exactly one, so a call carrying both would execute instead of being refused.
                    // Presence, not parseability: a field that is present but not a number still
                    // CLAIMS the form, so a call carrying it plus a valid other form supplies two
                    // forms and must be refused. Testing the parsed values instead would read an
                    // unparseable field as absent and execute the other one.
                    val hasPositionField = params.containsKey("position_seconds")
                    val hasReferenceField = params.containsKey("reference_position_ms")
                    if (hasPositionField == hasReferenceField) return@withLock refused("param_form_violation")
                    val positionSeconds = params.positionSeconds()
                    val referenceMs = params.referencePositionMs()
                    // A POSITION field that does not parse is its own decision, distinct from the
                    // reference branch's parse failure: the log must name the form that failed.
                    if (hasPositionField && positionSeconds == null) return@withLock refused("position_parse_failed")
                    if (hasPositionField && positionSeconds != null) {
                        // The signed semantics belong to the sink: a negative is an offset back from
                        // the episode end. Clamping it here would turn "seek back 30 s from the end"
                        // into "seek to the beginning", a different instruction.
                        // CALL BOUNDARY: traced before the owner is invoked, so a call that
                        // throws or never returns is distinguishable from a guard refusal --
                        // this line present without a dispatch/refusal line means the call
                        // itself never came back.
                        Trace.record(
                            Event(
                                Kind.Turn,
                                Reason.ActionCalling,
                                Source.Cloud,
                                generation = origin,
                                owner = myId,
                                requestId = requestId,
                                feedbackKind = "call/seek_to/position",
                            ),
                        )
                        val outcome = playbackSink.seekTo(positionSeconds, episodeDurationSeconds(), turnEpisodeId)
                        // HISTORY IS COMMITTED FROM THE ACCEPTED RESULT'S OWN PROVENANCE. Recording first
                        // meant a refused seek still appended its pre-action position; re-reading the live
                        // state afterwards would subject it to a later selection change. The owner decided
                        // the episode when it accepted, so its answer is what history uses.
                        // UNKNOWN IS NOT A REFUSAL. Treating it as one would make an unknowable
                        // execution look like "nothing happened, safe to retry" -- and a retry could
                        // REPEAT an operation the player already performed. History is committed only for
                        // what was OBSERVED to happen.
                        // EVERY ARM YIELDS THE TYPED OUTCOME. Mixing `return@withLock` with block values
                        // makes the `when`'s type ambiguous -- a `return@withLock` leaves the enclosing
                        // lambda rather than producing a value, so the expression's type collapses.
                        // RETURNED, NOT MERELY EVALUATED. A bare `when` here computes the outcome and
                        // then DISCARDS it, so execution falls through to the REFERENCE branch below and
                        // an ordinary seek is followed by a reference seek. The branch must RETURN its
                        // typed outcome.
                        return@withLock when (outcome) {
                            is EpisodeOperationResult.Refused -> refused("owner_refused")

                            is EpisodeOperationResult.Accepted -> {
                                capturePreActionPosition(
                                    positionSeconds * 1000L,
                                    outcome.episodeId,
                                    outcome.preActionPositionMs,
                                )
                                Trace.record(
                                    Event(
                                        Kind.Turn,
                                        Reason.ActionDispatched,
                                        Source.Cloud,
                                        generation = origin,
                                        owner = myId,
                                        requestId = requestId,
                                        feedbackKind = "seek_to/position",
                                    ),
                                )
                                ActionOutcome.Confirmed
                            }

                            // AN UNKNOWN OUTCOME RECORDS NOTHING: nothing established where the
                            // player ended up, so this attempt contributes no history.
                            is EpisodeOperationResult.Unknown -> {
                                Trace.record(
                                    Event(
                                        Kind.Turn,
                                        Reason.ActionUnknown,
                                        Source.Cloud,
                                        generation = origin,
                                        owner = myId,
                                        requestId = requestId,
                                        feedbackKind = "seek_to/position",
                                    ),
                                )
                                ActionOutcome.Unknown
                            }
                        }
                    }
                    // The reference branch is reached only when that form was supplied, so a null
                    // here means the value did not parse and the call is refused.
                    if (referenceMs == null) return@withLock refused("reference_parse_failed")
                    // A reference target with no usable mapping, or no episode to be a position IN, is
                    // refused rather than approximated -- and history is committed ONLY when the seek
                    // was ACCEPTED, against the episode it was bound to.
                    val outcome = seekToReference(referenceMs, turnEpisodeId, myId, requestId, origin)
                    // THE ONLY NULL: no episode binding. An uncovered mapping does not refuse --
                    // it seeks the estimate and schedules its correction -- so a null here names
                    // exactly one decision, and the line says it.
                    if (outcome == null) return@withLock refused("episode_binding_missing")
                    // THE REFERENCE FORM PRESERVES ALL THREE OUTCOMES TOO -- it previously narrowed to
                    // Accepted, which COLLAPSED Unknown into a refusal. History comes from the result,
                    // never a live re-read, and only an OBSERVED outcome records the target.
                    return@withLock when (outcome) {
                        is EpisodeOperationResult.Refused -> refused("owner_refused")

                        is EpisodeOperationResult.Accepted -> {
                            capturePreActionPosition(referenceMs, outcome.episodeId, outcome.preActionPositionMs)
                            Trace.record(
                                Event(
                                    Kind.Turn,
                                    Reason.ActionDispatched,
                                    Source.Cloud,
                                    generation = origin,
                                    owner = myId,
                                    requestId = requestId,
                                    feedbackKind = "seek_to/reference",
                                ),
                            )
                            ActionOutcome.Confirmed
                        }

                        is EpisodeOperationResult.Unknown -> {
                            Trace.record(
                                Event(
                                    Kind.Turn,
                                    Reason.ActionUnknown,
                                    Source.Cloud,
                                    generation = origin,
                                    owner = myId,
                                    requestId = requestId,
                                    feedbackKind = "seek_to/reference",
                                ),
                            )
                            ActionOutcome.Unknown
                        }
                    }
                }

                "pause" -> {
                    // Explicit pause is not ours to undo later — clear the
                    // obligation before the suspending call so a throw cannot
                    // leave us thinking we still own a pause the user asked for.
                    // The hold STAYS CLAIMED: the episode is paused exactly as the hold left
                    // it, so the correction cap (which counts only once playback can run again)
                    // must not start here. What changes is ownership of the release: the server
                    // asked for the pause, so the turn's end must NOT resume -- the suppression
                    // flag records that, and the server's resume (or a user play) lifts it.
                    serverPausedOverHold = true
                    // CALL BOUNDARY, same contract as the seeks: the line proves the sink
                    // REACHED the pause call. A successful pause emits no outcome line of its
                    // own, so marker-absence-of-later-lines does not by itself mean the call
                    // never returned -- only the seeks pair the marker with a guaranteed
                    // dispatch/refusal line.
                    Trace.record(
                        Event(
                            Kind.Turn,
                            Reason.ActionCalling,
                            Source.Cloud,
                            generation = origin,
                            owner = myId,
                            requestId = requestId,
                            feedbackKind = "call/pause",
                        ),
                    )
                    playbackSink.pause()
                    ActionOutcome.Confirmed
                }

                "resume" -> {
                    // THE EPISODE BINDING APPLIES TO RESUME. A resume is a player-state mutation, so it
                    // carries the same binding as the other mutations: it continues the recording the
                    // turn is about, and resuming a replacement episode would start audio the user never
                    // asked for, under a turn about a different recording. Refused when the selection
                    // has moved.
                    if (turnEpisodeId != null &&
                        playbackContextProvider.current().episodeId != turnEpisodeId
                    ) {
                        return@withLock refused("episode_binding_moved")
                    }
                    // Cleared before the suspending call so a throw cannot leave
                    // the flag describing a state we failed to reach.
                    serverPausedOverHold = false
                    releaseAutoPause()
                    // CALL BOUNDARY, same contract as the seeks: this line without a later
                    // outcome line means the resume call itself never came back.
                    Trace.record(
                        Event(
                            Kind.Turn,
                            Reason.ActionCalling,
                            Source.Cloud,
                            generation = origin,
                            owner = myId,
                            requestId = requestId,
                            feedbackKind = "call/resume",
                        ),
                    )
                    // Both the guard above and the sink's own binding decide, and the OUTCOME is what is
                    // reported: returning true unconditionally made a refused resume a delivered
                    // action, which is the same "counting a refusal as performed" defect as the seek.
                    // UNKNOWN IS NOT A REFUSAL (the seeks already honour this): collapsing it made an
                    // unestablished attempt read as "nothing happened, safe to retry".
                    when (val result = playbackSink.resume(turnEpisodeId)) {
                        is EpisodeOperationResult.Accepted -> {
                            Trace.record(
                                Event(
                                    Kind.Turn,
                                    Reason.ActionDispatched,
                                    Source.Cloud,
                                    generation = origin,
                                    owner = myId,
                                    requestId = requestId,
                                    feedbackKind = "resume",
                                ),
                            )
                            ActionOutcome.Confirmed
                        }

                        is EpisodeOperationResult.Refused -> refused("owner_refused")

                        is EpisodeOperationResult.Unknown -> {
                            Trace.record(
                                Event(
                                    Kind.Turn,
                                    Reason.ActionUnknown,
                                    Source.Cloud,
                                    generation = origin,
                                    owner = myId,
                                    requestId = requestId,
                                    feedbackKind = "resume",
                                ),
                            )
                            ActionOutcome.Unknown
                        }
                    }
                }

                "seek_relative" -> {
                    // delta_seconds is nullable for a reason: null means "no amount was stated,"
                    // which is the only case that applies the sink's own interval. A stated zero
                    // is a real delta meaning "stay put" — treated here as a no-op, matching
                    // the local executor's `0 -> Silent`. Falling through would move a user who
                    // named no movement by the interval, which is the defaulted-seek failure this
                    // dispatch exists to avoid.
                    //
                    // The match order matters and is load-bearing: a stated nonzero delta is
                    // matched FIRST, so it executes by its SIGN and its direction field is not
                    // consulted. Only a null delta consults `direction`, and only an unstated
                    // amount with an unrecognised direction reaches `else`. A stated delta whose
                    // direction string is unrecognised is NOT refused — it seeks by sign.
                    val delta = (params["delta_seconds"] as? Number)?.toInt()
                    val direction = params["direction"] as? String

                    // A skip's three outcomes are traced like a seek's: REFUSED names the
                    // owner's refusal, UNKNOWN the unestablished attempt, and an ACCEPTED skip
                    // dispatches. The mapping keeps `outcomeOf`'s outcomes exactly.
                    fun skip(result: EpisodeOperationResult): ActionOutcome {
                        when (result) {
                            is EpisodeOperationResult.Refused -> refused("owner_refused")

                            is EpisodeOperationResult.Unknown -> Trace.record(
                                Event(
                                    Kind.Turn,
                                    Reason.ActionUnknown,
                                    Source.Cloud,
                                    generation = origin,
                                    owner = myId,
                                    requestId = requestId,
                                    feedbackKind = "seek_relative",
                                ),
                            )

                            is EpisodeOperationResult.Accepted -> Trace.record(
                                Event(
                                    Kind.Turn,
                                    Reason.ActionDispatched,
                                    Source.Cloud,
                                    generation = origin,
                                    owner = myId,
                                    requestId = requestId,
                                    feedbackKind = "seek_relative",
                                ),
                            )
                        }
                        return outcomeOf(result)
                    }
                    when {
                        delta != null && delta != 0 -> {
                            // THE NESTED RESULT IS RETURNED, NOT DISCARDED. Ending this arm with a bare
                            // `ActionOutcome.Confirmed` threw away what the skip actually reported, so
                            // a REFUSED or UNKNOWN skip read as a confirmed one. `outcomeOf` maps all
                            // three.
                            if (delta > 0) {
                                skip(playbackSink.skipForward(delta, turnEpisodeId))
                            } else {
                                skip(playbackSink.skipBackward(-delta, turnEpisodeId))
                            }
                        }

                        delta == 0 -> {
                            // A DELIBERATE STAY-PUT, traced: without a line, a jump that moved
                            // nobody reads exactly like a delivered one. The outcome stays
                            // Confirmed -- the player IS where the user asked -- so this is a
                            // vocabulary line, not a refusal.
                            Trace.record(
                                Event(
                                    Kind.Turn,
                                    Reason.ActionNoOp,
                                    Source.Cloud,
                                    generation = origin,
                                    owner = myId,
                                    requestId = requestId,
                                    feedbackKind = "seek_relative/zero_delta_stated",
                                ),
                            )
                            ActionOutcome.Confirmed
                        }

                        // Neither amount nor direction stated: the spec explicitly permits the
                        // configured skip interval here, and the sink's own comment says null means
                        // exactly that.
                        delta == null && direction == null -> {
                            skip(playbackSink.skipForward(null, turnEpisodeId))
                        }

                        delta == null && direction == "backward" -> {
                            skip(playbackSink.skipBackward(null, turnEpisodeId))
                        }

                        delta == null && direction == "forward" -> {
                            skip(playbackSink.skipForward(null, turnEpisodeId))
                        }

                        // An unstated amount with a stated unrecognised direction: refused rather
                        // than defaulted. Falling through to forward would move a user who asked
                        // for nothing recognisable. The `when` value IS the return value — it must
                        // not be discarded, or the sink reports the turn as delivered while
                        // nothing moved.
                        else -> refused("relative_direction_unrecognized")
                    }
                }

                // An action this build does not know: nothing happened, and the turn must not be
                // counted as delivered on the strength of it.
                else -> refused("unsupported_action")
            }
        }
    }

    /**
     * Commits history for a reference seek's outcome and reports whether the turn ACTED.
     *
     * THE THREE OUTCOMES ARE DISTINCT AND STAY DISTINCT:
     *   Accepted -> the target was observed; record the pre-action provenance AND the target.
     *   Unknown  -> the attempt was made and nothing established its result; record NOTHING. A target
     *               would claim an observation nobody made, and a previous position with no destination
     *               describes a seek that has no history, and returning false would present an
     *               unknowable execution as "nothing happened".
     *   Refused  -> nothing happened; record nothing.
     */
    private fun capturePreActionPosition(
        targetReferenceMs: Long,
        acceptedEpisodeId: String?,
        preActionPositionMs: Long?,
    ) {
        // THE OWNER'S EPISODE IS THE SUBJECT, not a live re-read. This runs only once the operation was
        // ACCEPTED, and the accepted result carries the episode the owner decided on -- so the position
        // is recorded against the recording the action actually touched. Re-reading the provider here
        // would record against whatever a LATER selection change made current, which is a different
        // recording, and the accepted result is the only thing that can say otherwise.
        //
        // THE PRE-ACTION POSITION COMES FROM THE OWNER, NOT FROM A LATER READ. `preActionPositionMs`
        // was snapshotted by the manager at the mutation, so it IS the position before the action. The
        // provider answers "where is the client NOW", which after an accepted seek is the TARGET, not
        // the starting point -- reading it here would record the destination as the previous position.
        val previousPlaybackMs = preActionPositionMs
        // previous_reference_position_ms is a reference-timeline value on the
        // wire — convert from the playback timeline (ad/intro offset). When no
        // mapping exists yet, omit the field rather than send a wrong-timeline
        // value.
        // With no episode playing there is no playback instant to map onto the reference timeline,
        // so the previous reference is absent rather than derived from a substituted zero.
        val previousReferenceMs = previousPlaybackMs?.let { playbackMs ->
            fingerprintTimingManager
                .referenceTime(playbackMs.toInt())
                ?.let { referenceSeconds -> (referenceSeconds * 1000).toLong() }
        }
        // Recorded AGAINST THE EPISODE THE ACCEPTED OPERATION DECIDED ON, so a later turn about a
        // different episode cannot inherit it -- and so a selection change AFTER acceptance cannot
        // reattribute the position to a recording the action never touched. The live provider is the
        // wrong authority here: it answers "what is selected NOW", which is the question this is
        // deliberately not asking.
        // THE PROVENANCE IS NEVER WRITTEN ON ITS OWN: `record` is the only writer and takes both
        // values together, so a position with no destination cannot become history.
        if (acceptedEpisodeId == null) return
        cloudPlaybackContextState.record(
            // THE REQUESTED TARGET, not the pre-action position. These are two different quantities:
            // this is the reference-timeline position the action ASKED for, while `previousPlaybackMs`
            // above is where the client WAS. Passing the accepted operation's pre-action playback
            // position here would record a playback instant as the reference target -- a value on the
            // wrong timeline AND the wrong quantity.
            referencePositionMs = targetReferenceMs,
            previousReferencePositionMs = previousReferenceMs,
            episodeId = acceptedEpisodeId,
        )
    }

    /**
     * Seeks to a position expressed on the REFERENCE (ad-free) timeline.
     *
     * Requires a valid mapping; there is no fallback. Treating the reference milliseconds as sink
     * time assumes the two timelines coincide, which is exactly what dynamic ad insertion breaks --
     * the seek would land on the wrong audio while reporting success. `timeline-alignment` states the
     * fallback explicitly: `reference_position_ms` is null when alignment is unavailable, and the
     * server falls back to `client_position_ms` for transcript lookup. Nothing authorizes substituting
     * one timeline for the other, so an unavailable mapping refuses the action.
     *
     * @return true when the seek was performed, false when the mapping is unavailable.
     */
    // Seeks to a REFERENCE-timeline position, returning the OWNER'S ACCEPTED RESULT.
    //
    // THE RESULT CARRIES THE OWNER'S EPISODE AND PRE-POSITION, so the caller commits history from what
    // the accepted operation actually saw. Returning a bare Boolean forced the caller to read the live
    // provider, which a later selection change can overtake -- recording a position against an episode
    // the seek never touched.
    //
    // A reference position is a position IN a recording, so a null expectation is refused rather than
    // applied to whatever happens to be playing.
    private suspend fun seekToReference(
        referenceMs: Long,
        expectedEpisodeId: String?,
        turnId: Long,
        requestId: String? = null,
        origin: Long? = null,
    ): EpisodeOperationResult? {
        if (expectedEpisodeId == null) return null
        val referenceSeconds = referenceMs / 1000.0
        val playbackMs = fingerprintTimingManager.playbackTimeMs(referenceSeconds)
        if (playbackMs == null) {
            // The mapping does not cover the target. The request still acts: seek to the target plus
            // the already-observed offset, and let the correction loop refine it once matching
            // converges (`seekAndCorrect`).
            return seekAndCorrect(referenceMs, expectedEpisodeId, turnId, requestId, origin)
        }
        callSeekBoundary(turnId, requestId, origin, "call/seek_to/reference")
        return playbackSink.seekTo(
            (playbackMs / 1000).coerceAtLeast(0),
            episodeDurationSeconds(),
            expectedEpisodeId,
        )
    }

    /**
     * THE CALL BOUNDARY, not the guard boundary: traced immediately before the owner is invoked,
     * on the mapped and estimated paths alike, so a call that throws or never returns leaves this
     * line without a dispatch/refusal line -- the log then names the call itself as the point of
     * silence, which no guard refusal can be mistaken for.
     */
    private fun callSeekBoundary(owner: Long, requestId: String?, origin: Long?, form: String) {
        Trace.record(
            Event(
                Kind.Turn,
                Reason.ActionCalling,
                Source.Cloud,
                generation = origin,
                owner = owner,
                requestId = requestId,
                feedbackKind = form,
            ),
        )
    }

    /**
     * Seeks an uncovered reference target and schedules its refinement (`timeline-alignment` §
     * Action position conversion).
     *
     * The ESTIMATE comes from the nearest covered point BEFORE the target: the mapping's observed
     * offset there is the one already-known fact about how the two timelines differ. With no mapping
     * at all, the target is used as-is, on the timeline the client has.
     *
     * Matching keeps running after the seek; [launchSeekCorrection] carries the refinement, and this
     * function reports the outcome of the estimate seek itself — the action the turn performed and
     * the one whose provenance is recorded.
     */
    private suspend fun seekAndCorrect(
        referenceMs: Long,
        expectedEpisodeId: String?,
        turnId: Long,
        requestId: String? = null,
        origin: Long? = null,
    ): EpisodeOperationResult {
        val targetSeconds = referenceMs / 1000.0
        val estimateMs = fingerprintTimingManager.mappingSnapshot
            .filter { it.referenceTime <= targetSeconds }
            .maxByOrNull { it.referenceTime }
            ?.let { nearest -> (targetSeconds - (nearest.referenceTime - nearest.playbackTime)) * 1000 }
            ?.toInt()
            ?.coerceAtLeast(0)
            ?: referenceMs.toInt().coerceAtLeast(0)
        callSeekBoundary(turnId, requestId, origin, "call/seek_to/reference")
        val result = playbackSink.seekTo(
            estimateMs / 1000,
            episodeDurationSeconds(),
            expectedEpisodeId,
        )
        if (result !is EpisodeOperationResult.Accepted) return result
        // ONE PENDING CORRECTION AT A TIME: a newer uncovered seek supersedes the previous loop, so
        // two corrections cannot fight over the same player.
        //
        // THE BASELINE VERSION IS CAPTURED HERE, NOT IN THE LOOP. The loop runs on its own scope and
        // may start long after this seek; a version read there would already include the convergence
        // this correction exists to observe.
        val versionAtEstimate = fingerprintTimingManager.mappingVersion.value
        pendingSeekCorrection.getAndSet(
            launchSeekCorrection(referenceMs, estimateMs, expectedEpisodeId, turnId, versionAtEstimate),
        )?.cancel()
        return result
    }

    /**
     * Watches the mapping until it converges, then re-seeks to the target's mapped position — at
     * most [SEEK_MAX_CORRECTIONS] times, and only while it differs from the current position by more
     * than [SEEK_CORRECTION_THRESHOLD_SECONDS].
     *
     * ANY LATER PLAYBACK CHANGE STANDS THE CORRECTION DOWN: a playback command from outside the
     * voice path, a user seek ([userSeeks]), or a newer cloud turn — the player now belongs to
     * someone else, and re-seeking a position computed before their change would move a player this
     * request no longer owns. A seek surfaces on the seek stream — the voice path's own corrective
     * seek included — so emissions that arrive while a corrective seek is in flight are NOT a user's
     * hand and are ignored. The checks are point-in-time observations on this loop's own schedule;
     * the corrective seek remains episode-bound in the sink, so a change landing inside its final
     * step is refused by the owner rather than applied cross-episode.
     *
     * CONVERGENCE IS MEASURED AT THE PLAYHEAD. At the live position `p`, with `r` the matched
     * reference heard there, the target sits at `T = p + (target − r)`; `s` is where this action's
     * estimate seek or last correction landed. `T` more than 3 s before `s` is overshoot -- the
     * estimate assumed ads that are not there -- and more than 3 s after `p` means the target is
     * still ahead; both seek to `T`. In between, playback reached the target on its own, and no
     * correction happens: an unplayed ad between `s` and the target must not be jumped by its
     * length. No elapsed-time term is used, so time inside an ad cannot shift the result. The loop
     * ends when `T` is in range, at the correction cap, or when
     * the window closes without a covered read.
     *
     * THE SUPPRESSION IS HELD ACROSS THE LOOP'S SUSPENSION, not around the seek call alone: the
     * watcher only runs while this loop is suspended, so an emission queued by the corrective seek
     * is drained during the next delay — while it can still be recognized as our own.
     */
    private fun launchSeekCorrection(
        targetReferenceMs: Long,
        estimateMs: Int,
        expectedEpisodeId: String?,
        turnId: Long,
        versionAtEstimate: Long,
    ): Job = seekCorrectionScope.launch {
        val startRevision = playbackCommandRevision()
        val userSeeked = AtomicReference(false)
        val ownSeekInFlight = AtomicReference(false)
        val watchUserSeek = launch {
            userSeeks.collect { if (!ownSeekInFlight.get()) userSeeked.set(true) }
        }
        try {
            var positionMs = estimateMs
            var corrections = 0
            var waitedMs = 0L
            var lastVersion = versionAtEstimate
            val seekWallMs = elapsedNowMs()
            while (corrections < SEEK_MAX_CORRECTIONS) {
                if (correctionSuperseded(startRevision, turnId, userSeeked)) return@launch
                if (waitedMs >= SEEK_CORRECTION_WINDOW_MS) return@launch
                // THE WALL-CLOCK CAP. In any case 120 s of wall time ends the session -- but it
                // counts from the ANSWER HOLD'S RELEASE, not from the seek: the hold pauses
                // playback while the answer is spoken, matching cannot advance during it, and a
                // long answer must not expire the session before matching can resume. While the
                // hold is open the cap has not started; with no hold at all the seek is the anchor.
                if (!playerAutoPaused) {
                    // ONLY A RELEASE AFTER THIS ACTION'S SEEK MOVES THE ANCHOR. The sink records the
                    // last pause any turn released; anchored naively, an earlier turn's release
                    // minutes ago would already be past the cap on this action's first poll and end
                    // a correction before it starts.
                    val capAnchorMs = maxOf(seekWallMs, pauseReleasedAtMs ?: seekWallMs)
                    if (elapsedNowMs() - capAnchorMs >= SEEK_CORRECTION_WALL_CAP_MS) return@launch
                }
                // THE DELAY IS WHERE THE WATCHER DRAINS, so the suppression from a corrective seek
                // must still be set while it suspends: an emission queued by that seek is processed
                // here, while it can still be recognized as our own. Cleared only after the drain.
                delay(SEEK_CORRECTION_POLL_MS)
                ownSeekInFlight.set(false)
                // THE WINDOW COUNTS PLAYING TIME. Matching only advances while audio plays, and
                // the hold pauses playback while the answer is spoken, so wall time -- most of it
                // spent paused -- would use the window up before matching could start.
                if (isHostPlaying()) waitedMs += SEEK_CORRECTION_POLL_MS
                val version = fingerprintTimingManager.mappingVersion.value
                if (version == lastVersion) continue
                lastVersion = version
                // LOCATE THE TARGET FROM THE PLAYHEAD (timeline-alignment step 2). At the live
                // position `p`, with `r` the matched reference heard there, the target sits at
                // `T = p + (target − r)`. No elapsed-time term: time spent inside an ad, where
                // nothing matches, must not shift the result. Seek to `T` only when it is more than
                // 3 s BEFORE where this action's last seek landed (`positionMs` -- overshoot: the
                // estimate assumed ads that are not there) or more than 3 s after `p` (the target is
                // still ahead). In between, playback has reached the target on its own -- including
                // through an unplayed ad, whose length must not be jumped over.
                val playheadMs = currentPlaybackPositionMs() ?: continue
                val matchedReferenceSec = fingerprintTimingManager.matchedReferenceTime(playheadMs)
                    ?: continue
                val targetLandingMs =
                    (playheadMs + (targetReferenceMs / 1000.0 - matchedReferenceSec) * 1000).toInt()
                val thresholdMs = (SEEK_CORRECTION_THRESHOLD_SECONDS * 1000).toInt()
                val reachedOnItsOwn =
                    targetLandingMs >= positionMs - thresholdMs && targetLandingMs <= playheadMs + thresholdMs
                if (reachedOnItsOwn) return@launch
                positionMs = targetLandingMs.coerceAtLeast(0)
                corrections += 1
                if (correctionSuperseded(startRevision, turnId, userSeeked)) return@launch
                ownSeekInFlight.set(true)
                playbackSink.seekTo(
                    positionMs / 1000,
                    episodeDurationSeconds(),
                    expectedEpisodeId,
                )
            }
        } finally {
            watchUserSeek.cancel()
        }
    }

    private fun correctionSuperseded(startRevision: Long, turnId: Long, userSeeked: AtomicReference<Boolean>): Boolean = playbackCommandRevision() != startRevision || userSeeked.get() || (activeTurnId != 0L && activeTurnId != turnId)

    private fun Map<String, Any?>.positionSeconds(): Int? {
        val value = this["position_seconds"] ?: return null
        return when (value) {
            is Number -> value.toInt()
            else -> null
        }
    }

    private fun Map<String, Any?>.referencePositionMs(): Long? {
        val value = this["reference_position_ms"] ?: return null
        return when (value) {
            is Number -> value.toLong()
            else -> null
        }
    }

    companion object {

        /** How long a successor cloud turn waits for an interrupted predecessor's terminal. */
        private const val SETTLEMENT_WAIT_MS = 3_000L

        /**
         * How long the hold's pause may suspend before the turn stops waiting on it. The route is
         * already open and the answer waits on the same decision, so a pause that never returns
         * (a wedged play-queue load) must not swallow the turn: past this the hold is left claimed
         * and the turn proceeds, with the release still owed and still guarded.
         */
        private const val HOLD_PAUSE_DEADLINE_MS = 3_000L

        /**
         * Codes that may be persisted verbatim in the lifecycle trace; anything else becomes
         * "unknown". The server vocabulary is asked of [CloudRouteErrorCodes] rather than copied
         * here: two lists drifted once already, leaving a speech outage named in the Timber line
         * and "unknown" in the trace support actually reads. Only the two non-code terminal
         * markers are local, because they are not error codes at all.
         */
        private val PERSISTABLE_TERMINAL_MARKERS: Set<String> = setOf("done", "interrupted")

        /**
         * The wire vocabulary a trace line may carry verbatim. The decoder only
         * requires nonblank strings, so raw tool/action values could put
         * arbitrary frame text into the persisted log; anything outside this
         * set collapses to a fixed marker.
         */
        private val KNOWN_TOOLS = setOf("playback", "feedback")
        private val KNOWN_ACTIONS = setOf("seek_to", "pause", "resume", "seek_relative", "send")

        private fun actionToken(value: String): String = if (value in KNOWN_TOOLS || value in KNOWN_ACTIONS) value else "unrecognized"

        private fun isPersistableErrorCode(code: String): Boolean = CloudRouteErrorCodes.isRecognised(code) || code in PERSISTABLE_TERMINAL_MARKERS

        /** The frame-type vocabulary a LOCAL_PARSE_ERROR line may carry verbatim; anything else is [unknown]. */
        private val PERSISTABLE_PARSE_TYPES: Set<String> =
            setOf("connected", "action", "result", "pending_resolution", "done", "error", "unrecognized")

        private const val KEY_CLOUD_COMING_SOON = "general.cloud_coming_soon"
        private const val KEY_CLOUD_ERROR_PREFIX = "cloud_error_"
        private const val KEY_CLOUD_ERROR_GENERIC = "cloud_error_generic"
        private const val KEY_CLOUD_INCOMPLETE_TURN = "general.cloud_incomplete_turn"
        private const val KEY_SIGN_IN_REQUIRED = "general.sign_in_required"
        private const val KEY_FEEDBACK_READBACK = "feedback.readback"
        private const val KEY_FEEDBACK_SENT = "feedback.sent"
        private const val KEY_FEEDBACK_FAILED = "feedback.failed"
        private const val KEY_TERMS_OUTDATED_FOREGROUND = "general.terms_outdated_foreground"
        private const val KEY_TERMS_OUTDATED_BACKGROUND = "general.terms_outdated_background"

        /**
         * Reference-time difference under which a converged mapping counts as ON the target, so no
         * corrective seek fires (timeline-alignment: re-seek by the difference if greater than 3 s).
         */
        internal const val SEEK_CORRECTION_THRESHOLD_SECONDS = 3.0

        /** Corrections a single uncovered reference seek may make. */
        internal const val SEEK_MAX_CORRECTIONS = 2

        /** How long a correction waits for the mapping to converge before giving up. */
        // (playing time -- see the loop comment)
        private const val SEEK_CORRECTION_WINDOW_MS = 60_000L

        /** The session's wall-clock ceiling, anchored at the answer hold's release or the seek. */
        private const val SEEK_CORRECTION_WALL_CAP_MS = 120_000L

        /** How often the correction loop re-reads its cancellation and convergence signals. */
        private const val SEEK_CORRECTION_POLL_MS = 250L

        /** What the turn's playback action achieved, as far as the client could OBSERVE. */
        internal enum class ActionOutcome {
            /** No action was performed or attempted. */
            None,

            /** The action was ISSUED and its outcome could not be established. */
            Unknown,

            /** The action was CONFIRMED performed. */
            Confirmed,
        }

        // Combines two action outcomes, keeping the STRONGEST evidence but never downgrading an observation.
        //
        // UNKNOWN IS NEVER REDUCED TO None: an attempted-but-unknowable action must not become "nothing
        // happened" merely because a later action in the same turn did nothing. Nor is it upgraded to
        // Confirmed: nothing observed it happening.

        /** Maps an episode operation's three outcomes onto the turn's action outcome. */
        internal fun outcomeOf(result: EpisodeOperationResult): ActionOutcome = when (result) {
            is EpisodeOperationResult.Accepted -> ActionOutcome.Confirmed
            is EpisodeOperationResult.Unknown -> ActionOutcome.Unknown
            is EpisodeOperationResult.Refused -> ActionOutcome.None
        }

        /**
         * Aggregates the outcomes of INDEPENDENT actions within a turn.
         *
         * These actions do not depend on each other, so one confirmed action is a confirmed action
         * regardless of a sibling's fate.
         */
        internal fun mergeActionOutcome(previous: ActionOutcome, next: ActionOutcome): ActionOutcome = when {
            previous == ActionOutcome.Confirmed || next == ActionOutcome.Confirmed -> ActionOutcome.Confirmed
            previous == ActionOutcome.Unknown || next == ActionOutcome.Unknown -> ActionOutcome.Unknown
            else -> ActionOutcome.None
        }
    }
}
