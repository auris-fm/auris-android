package au.com.shiftyjelly.pocketcasts.voicecontrol.service

import android.Manifest
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.annotation.RequiresPermission
import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupListening
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackend
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackendSelector
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.CanaryFlashBackend
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.SenseVoiceBackend
import au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.VoiceLifecycleDiagnostics.Event
import au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.VoiceLifecycleDiagnostics.Kind
import au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.VoiceLifecycleDiagnostics.Reason
import au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.VoiceLifecycleDiagnostics.Source
import au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder
import au.com.shiftyjelly.pocketcasts.voicecontrol.engine.VoiceAsrEngine
import au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.AudioFeedbackRenderer
import au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.EarconId
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.EnabledByUserCondition
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlGate
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlRuleState
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotYieldingMicCondition
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceResponse
import au.com.shiftyjelly.pocketcasts.voicecontrol.mode.CaptureResumption
import au.com.shiftyjelly.pocketcasts.voicecontrol.mode.ListeningMode
import au.com.shiftyjelly.pocketcasts.voicecontrol.mode.ListeningModePolicy
import au.com.shiftyjelly.pocketcasts.voicecontrol.mode.shouldPlayListeningStartCue
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognitionContext
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognizer
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.CloudRouteActionOutcome
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.PlaybackContextMonitor
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.VoiceActionOutcome
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.VoicePlaybackIntentExecutor
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.windowGenerationOf
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AcquisitionResult
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AndroidAudioRouteMonitor
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRoute
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRouteMonitor
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.MicExposure
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.RouteAcquisition
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.keepsPendingAcquisition
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.toMicExposure
import au.com.shiftyjelly.pocketcasts.voicecontrol.upload.observation.ExecutionOutcome
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import timber.log.Timber
import au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.VoiceLifecycleDiagnostics as Trace

@AndroidEntryPoint
class VoiceControlService : Service() {

    @Inject lateinit var gate: VoiceControlGate

    @Inject lateinit var notificationManager: VoiceControlNotificationManager

    @Inject lateinit var voiceRecognizer: VoiceRecognizer

    @Inject lateinit var voicePlaybackIntentExecutor: VoicePlaybackIntentExecutor

    /**
     * The early-connection owner, injected so the session's teardown can close an unspent
     * pre-opened socket. A non-null `lateinit` because tests construct the service without
     * injection, so the teardown guards with `isInitialized`.
     */
    @Inject
    lateinit var earlyConnectionOpener: au.com.shiftyjelly.pocketcasts.repositories.cloud.EarlyConnectionOpener

    /**
     * The clarification-dialog owner, injected so its abandonment reports can be bound to the cloud
     * sink's retention release.
     *
     * Field injection rather than a constructor dependency: the ROUTER already reaches this manager,
     * and the sink is reachable from it, so making the sink depend on the manager closes a cycle Hilt
     * rejects outright.
     */
    @Inject lateinit var voiceDialogManager:
        au.com.shiftyjelly.pocketcasts.voicecontrol.dialog.VoiceDialogManager

    /**
     * The app's live app-owned confirmation (voice-intents.md > Multi-turn and Confirmation). It
     * lasts only as long as the voice conversation: the pending confirmation is cancelled when the
     * grace period CLOSES (the inactivity timeout, a route change or capture becoming disallowed —
     * a wake word during the window only resets the timer and does not cancel it) and when its
     * read-back is interrupted.
     *
     * A non-null `lateinit` because tests construct the service without injection, so the
     * grace-close guard checks `isInitialized` (same as [earlyConnectionOpener]).
     */
    @Inject lateinit var pendingConfirmations:
        au.com.shiftyjelly.pocketcasts.voicecontrol.dialog.PendingConfirmationStore

    @Inject lateinit var intentDispatcher: VoiceIntentDispatcher

    @Inject lateinit var playbackContextMonitor: PlaybackContextMonitor

    @Inject lateinit var audioRouteMonitor: AndroidAudioRouteMonitor

    @Inject lateinit var listeningModePolicy: ListeningModePolicy

    @Inject lateinit var voiceAsrEngine: dagger.Lazy<VoiceAsrEngine>

    /**
     * One voice session at a time over the process-wide voice resources. The engine, the ASR
     * backends and the intent router are singletons, while every guard in this class belongs to one
     * instance, so a second instance would otherwise start over resources this one is still
     * releasing.
     */
    @Inject lateinit var voiceSessionGate: VoiceSessionGate

    @Inject lateinit var asrBackendSelector: AsrBackendSelector

    @Inject lateinit var modelDownloadController: au.com.shiftyjelly.pocketcasts.voicecontrol.download.ModelDownloadController

    @Inject lateinit var playbackBufferRecorder: PlaybackBufferRecorder

    @Inject lateinit var modelManager: au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelManager

    @Inject lateinit var setupAllowsListeningCondition: au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.SetupAllowsListeningCondition

    @Inject lateinit var setupWakeWordRelay: au.com.shiftyjelly.pocketcasts.voicecontrol.setup.SetupWakeWordRelay

    @Inject lateinit var voiceControlServiceController: VoiceControlServiceController

    @Inject lateinit var audioFeedbackRenderer: AudioFeedbackRenderer

    @Inject lateinit var gracePeriodSignal: GracePeriodSignal

    @Inject lateinit var routeAcquisition: RouteAcquisition

    @Inject lateinit var captureStateHolder: VoiceControlCaptureStateHolder

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var modeJob: Job? = null
    private var setupListeningJob: Job? = null
    private var acquisitionJob: Job? = null

    /**
     * A capture start was refused (`confirmCaptureStream` could not open a stream) while an
     * acquisition attempt was in flight. The refusal is not final: the attempt keeps the
     * routing it acquired, and when its selection completes the confirmed publish may carry an
     * UNCHANGED route (the SCO broadcast already fixed it), which StateFlow drops — so without
     * this the observer would never be re-run and the refused start never get its turn.
     */
    private var startRefusedWhileAcquiring = false

    /**
     * The one watcher of the offered surface, for this instance's whole life. Android delivers every
     * later start request as another `onStartCommand` to the SAME live instance, so a watcher launched
     * per command would add a collector each time and keep it until the scope dies.
     */
    private var offeredSurfaceJob: Job? = null

    /** The teardown currently running, so a stop can return a job that really completes. */
    private var stopInFlightJob: Deferred<TeardownResult>? = null

    /** The process-wide session this instance holds, once its start was admitted. */
    @Volatile
    private var voiceSession: VoiceSessionGate.Session? = null

    /**
     * The session the current teardown owns, which is not always [voiceSession]: a stop with no start
     * takes a free gate for itself, and that claim belongs to the teardown rather than to any start.
     * Both the completion callback and the retry read this, so a held idle stop can still finish its
     * release -- reading the start's field there would find nothing and hold the gate for good.
     */
    @Volatile
    private var teardownSession: VoiceSessionGate.Session? = null

    // ONE OWNER of the session lifecycle: start/attached/committed/ended
    // are queued events on a single lane; the state machine is Starting -> Live(job) -> Ended and
    // Live requires an active job. A session's Ended is the only thing the job's completion
    // handler posts; the accounting runs serialized on Main (budget, log, recovery nudge).
    private val engineStart = EngineSessionLifecycle(
        actions = object : EngineSessionLifecycle.Actions {
            override fun admitStart(session: EngineSessionLifecycle.Session): Job? = this@VoiceControlService.admitStart(session)

            override fun beginEngine(session: EngineSessionLifecycle.Session, backend: Any): Job? = this@VoiceControlService.beginEngine(session, backend as AsrBackend)

            override fun publishLive(session: EngineSessionLifecycle.Session) {
                spentRestartSessionId = null
                publishLiveCapture(session)
            }

            override fun publishCapture(running: Boolean) = captureStateHolder.update(running)

            override fun stopEngineAndRelease() {
                voiceAsrEngine.get().stop()
                routeAcquisition.release()
            }

            override fun releaseRouting() {
                // A spent restart whose attempt never reached Live (the attach failed) is the
                // restart failing: log it exactly once, at the release the owner runs.
                if (spentRestartSessionId != null) {
                    spentRestartSessionId = null
                    // voice-control-core.md > Microphone lifecycle logging: the restart was
                    // attempted and failed to start.
                    Timber.e("[VoicePipeline] mic_restart_withheld: reason=start_failed ran_ms=0")
                }
                routeAcquisition.release()
            }

            override fun onDeath(session: EngineSessionLifecycle.Session, ranMs: Long) = processSessionEnded(session, ranMs)

            override fun applyLiveStop(reason: EngineSessionLifecycle.StopReason) {
                // The owner's table decided Live; this is the whole effect, in table order.
                voiceAsrEngine.get().stop()
                routeAcquisition.release()
                if (!reason.logUserRequested) captureResumption.onCaptureEnded()
                reason.logReasons?.let { logCaptureStopped(it, reason.logUserRequested) }
                when (reason.kind) {
                    EngineSessionLifecycle.StopReason.Kind.Eligibility ->
                        recordStoppedTraces(Reason.EligibilityOff, Source.ServiceObserver)

                    EngineSessionLifecycle.StopReason.Kind.Intentional,
                    EngineSessionLifecycle.StopReason.Kind.Shutdown,
                    -> recordStoppedTraces(Reason.ServiceStopped, Source.ServiceStop)
                }
                clearCaptureState()
                Timber.i("[VoicePipeline] engine stopped")
            }

            override fun isGateAllowed(): Boolean = gate.state.value.allowed
        },
    )

    // One atomic shutdown barrier: closing it refuses every later start and returns every job owned
    // At that instant, which is what a snapshot-then-cancel cannot do (reviewers 902e0c1a1,
    // Cce1f100, 9045dd43).
    private val shutdownBarrier = ShutdownBarrier()
    private var wiredBackend: au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackend? = null
    private var captureWasEverActive = false
    private var acquisitionLogged = false
    private var lastObserverDecision: String? = null

    /** The automatic-restart cap, consulted by every start decision. */
    private val captureRestartBudget = CaptureRestartBudget()

    // True between an unexpected capture end and the restart the spec granted being spent: the
    // release-triggered re-entry that follows the termination is that restart, and it must spend
    // the credit — a later trigger-driven attempt must not. Cleared where the budget re-arms
    // (a real trigger) and on a user-driven reset, never on an arbitrary observer emission.
    private var pendingAutomaticRestart = false

    // voice-intents.md: the listening-start cue is for a session the user started; every
    // automatic resumption of capture already listening is silent. This is fed one call per
    // event; CaptureResumption answers whether the next start is a resumption.
    private val captureResumption = CaptureResumption()

    // Set by the re-confirmation bound when it expires; lets beginAutomaticRestart bypass the
    // acquisition/startable gates on its next run, so a restart whose emissions never came is
    // attempted anyway (what a plain start would have done) instead of waiting forever.
    private var restartReconfirmationExpired = false
    private var reconfirmationTimer: Job? = null

    /**
     * ONE user fresh start: the user turning voice control off (settings) or driving a service
     * start clears, together, the automatic-restart cap, any pending restart, and the resumption
     * the next cue decision would read — the session that follows is the user's, and it cues.
     */
    private fun resetForUserFreshStart() {
        captureRestartBudget.reset()
        clearPendingRestart()
        captureResumption.onUserStart()
    }

    /**
     * ONE place clears a pending restart: the flag that lets beginAutomaticRestart bypass the
     * re-confirmation gates must never outlive the pending restart it belongs to, or the NEXT
     * restart would skip those gates outright and start on released routing.
     */
    private fun clearPendingRestart() {
        pendingAutomaticRestart = false
        restartReconfirmationExpired = false
        reconfirmationTimer?.cancel()
        reconfirmationTimer = null
    }

    /**
     * How long a restart granted but waiting on acquisition re-confirmation may wait for the
     * route/availability emissions that bring its decision back. A little above the route
     * monitor's 500 ms debounce, which is the longest normal settling takes: when the platform
     * has already torn the link down before our release, those emissions never come at all, and
     * past this bound the restart is attempted rather than left pending in silence.
     */
    private val restartReconfirmationBoundMs = 1_500L

    /**
     * The observer's restart wake-up: bumped to ask the mode observer to re-evaluate capture
     * after it ended on its own. The observer is the single owner of engine starts, so recovery
     * signals it rather than starting the engine from another coroutine, which could race an
     * in-flight start.
     *
     * Strictly increasing: a wall-clock value would conflate two nudges in the same real
     * millisecond, and StateFlow would drop the second one — the expiry nudge could land in
     * exactly the silence it exists to break.
     */
    private val captureRestartSignal = MutableStateFlow(0L)
    private fun nudgeCaptureRestart() {
        captureRestartSignal.value = captureRestartSignal.value + 1L
    }
    private var mediaSession: MediaSession? = null
    private var currentMode: ListeningMode = ListeningMode.Off

    /** Last route seen by the mode/route observer, so a change (not a recomputation) retires. */
    private var lastObservedRoute: AudioRoute? = null

    // NO-LOOP RULE (voice-control-core.md > Route acquisition): a FAILED acquisition attempt
    // must not be retried while its trigger surface is unchanged — the next emission of any
    // combine source (an unrelated gate flicker, a restart-signal bump) would otherwise start
    // a new attempt against the same still-present headset, bounded only by the silent restart
    // cap. Record the availability the attempt failed against; skip further attempts while it
    // is unchanged. Clear it when availability changes, or when the overall gate goes
    // Blocked -> Allowed — a blocker clearing is a new trigger for any blocker, not only the
    // user toggle (a rule change that never leaves Allowed is not). The recorded value is the
    // availability the attempt STARTED with, not the one read at failure: a device-set change
    // arriving mid-attempt (rule 2's coalesced trigger) then reads as different, and the next
    // observer run attempts again. A failure while the gate is not Allowed records nothing:
    // that attempt was abandoned by a blocker, and the blocker clearing is itself the trigger.
    private var failedAttemptAvailability: AudioRoute? = null

    /**
     * Set when a surface other than the one a failed attempt was recorded against has been offered
     * since that failure. The record describes the situation only while its surface has been
     * continuously offered: once a different surface has been seen, a later return to the recorded
     * answer is a new situation, not the failed one.
     */
    private var failedAttemptSurfaceLeft = false

    /** The skip log fires once per recorded failure, not on every observer run that re-checks it. */
    private var failedAttemptSkipLogged = false

    // Set only when the GATE was Blocked during the attempt (rule 2's coalescing, narrowed to
    // what the spec calls a trigger): route or restart-signal emissions during an attempt are
    // normal side effects of setting SCO up, and a device-set change is already covered by
    // recording the START availability — only a blocker clearing mid-attempt needs this flag.
    @Volatile private var gateBlockedDuringAttempt = false

    /** The last observed eligible input set (sorted device IDs) the settle rule compares. */
    private var lastConnectedInputIdentity: String? = null

    /**
     * The input identity capture DIED on, recorded before the death handling releases routing.
     * A device change re-arms the budget only when the identity settles on a usable input that
     * differs from this — so the release's own enumeration blip (the SCO input vanishing and
     * returning) cannot re-arm it.
     */
    private var deviceIdentityCaptureDiedOn: String? = null
    private var lastGateAllowedSeenByObserver: Boolean? = null

    /**
     * Why the last teardown declined to release, or null when it released cleanly.
     *
     * A teardown that leaves resources in place is NOT a success: the audio stack may still be held
     * and a retry is required. This makes that visible to whatever observes the teardown job
     * instead of reporting a normal completion.
     */
    internal var teardownFailure: TeardownFailure? = null

    // READ-ONLY observation for controls. `releasedResources` itself stays private and mutable
    // only inside the service; these expose the teardown's outcome, not its levers.
    internal val releasedKinds: Set<String> get() = releasedResources.toSet()

    internal val currentTeardown: Deferred<TeardownResult>? get() = stopInFlightJob

    internal val allReleaseKinds: List<String> get() = ALL_RELEASES

    // What a HELD teardown already released. A retry must skip these: repeating a media-session or
    // renderer release is destructive, not merely redundant (spec d885d207).
    private val releasedResources = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    // Guards creation of a retry so two concurrent stops cannot each publish an attempt, letting an
    // older one overwrite a newer one.
    private val retryLock = Any()

    // The settled record for the CURRENT teardown attempt (reviewers 9f873b94 + a9271b39).
    // Volatile rather than CAS: the newest attempt is authoritative, and every read sees a whole
    // Record instead of a partially applied one.
    @Volatile
    private var teardownOutcome: TeardownOutcome? = null

    companion object {
        // A barrier-owned job that never finishes must not hang the teardown; the engine quiescence
        // check below still decides whether resources may be released.
        private const val BARRIER_JOIN_TIMEOUT_MS = 5_000L

        /**
         * How long a start waits for a previous session's release. Longer than the teardown's own
         * join bound so a normal teardown is waited out rather than refused, and finite so a stuck
         * one cannot make voice permanently unavailable.
         */
        private const val SESSION_ACQUIRE_TIMEOUT_MS = 10_000L

        // Every kind of resource this service releases, in release order. Shared by the initial
        // teardown and the retry so both track progress identically.
        private val ALL_RELEASES = listOf(
            "backend",
            "session",
            "recognizer",
            "feedback",
            "notification",
            "foreground",
        )

        internal const val STOP_ACTION = "au.com.shiftyjelly.pocketcasts.voicecontrol.action.STOP"

        /** The spec's closed runtime-reason mapping for a pipeline that ended on its own. */
        private const val REASON_CAPTURE_FAILURE = "capture_failure"
        private const val REASON_USER_STOP = "user_stop"
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP_ACTION) {
            // Stop came from the user, not from Android: the controller must not bring the service
            // back on the next foreground, or the button would silently do nothing.
            voiceControlServiceController.onServiceStoppedByUser()
            // ONE STOP AUTHORITY: the platform path stops through the seam.
            observeTeardown(lifecycle.stop())
            return START_NOT_STICKY
        }
        // ONE START AUTHORITY: this platform path starts through the seam, not around it.
        watchOfferedSurface()
        lifecycle.start()
        return START_NOT_STICKY
    }

    /**
     * Drives one turn's spoken response through the renderer with this service's failure handling
     * attached. Extracted from the coroutine so the production connection — the assignment below —
     * is observable to a test, which must fail if it is removed: a test that installs its own
     * callback verifies the callback, not that the service installs one.
     */
    internal suspend fun renderWithFailureHandling(
        intent: au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent,
        // THE REQUEST-OWNED OUTCOME, supplied by the caller that dispatched this turn. The value belongs
        // to the REQUEST: a field on the executor would be shared between turns, and a later reader could
        // not tell whose outcome it was.
        turnOutcome: VoicePlaybackIntentExecutor.TurnOutcome = VoicePlaybackIntentExecutor.TurnOutcome(),
        // The utterance's admitted id, for the executor's timing mark.
        requestId: String? = null,
    ) {
        VoiceControlServiceWiring.attachPlaybackFailureHandling(audioFeedbackRenderer)
        // The transport can throw: its channel closes with a cause when a terminal event is refused,
        // and `execute` has no try/catch. Left uncaught the throw escapes this method, so the user
        // hears nothing for a command they did give -- and at the call site it also skips the
        // turn's grace cleanup, which runs after this returns. Feedback is the user-facing contract,
        // so the failure is turned into one here rather than propagated.
        // THE REQUEST-OWNED ACTION OUTCOME IS CONSUMED HERE, at the production caller, and it CHANGES
        // WHAT IS REPORTED. `execute` returns the FEEDBACK; the outcome is a separate fact about whether
        // the action it dispatched actually ran. Reading only the feedback would let an action whose
        // outcome could not be established pass as a delivered turn.
        val response = try {
            voicePlaybackIntentExecutor.execute(intent, outcome = turnOutcome, timingRequestId = requestId)
        } catch (cancellation: kotlinx.coroutines.CancellationException) {
            // CANCELLATION AT THE EXECUTE→HANDOFF BOUNDARY: the sink may already
            // have transferred this turn's hold to the renderer path. Rethrow without releasing and
            // the hold is orphaned — the render handoff below never runs. Release whatever was
            // transferred (a no-op when nothing was), then rethrow so structured concurrency unwinds.
            val cancelledIntent = intent as? au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent.CloudRoute
            gracePeriodSignal.releaseUnhandedOffHold(cancelledIntent?.logicalRequestId, cancelled = true)
            throw cancellation
        } catch (failure: Exception) {
            Timber.w(failure, "[VoicePipeline] command failed")
            VoiceResponse.Earcon(EarconId.ERROR)
        }
        // Carry the cloud turn's request ID into the renderer for diagnostic join.
        val cloudIntent = intent as? au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent.CloudRoute
        val renderRequestId = cloudIntent?.logicalRequestId
        // ACKNOWLEDGED HANDOFF: the renderer accepts ownership of the hold by
        // returning true. If it cannot (disposed, non-spoken, or a throw before acceptance), the
        // service releases the transferred hold here at the actual failure boundary — never leaving
        // it in the map. Cancellation is re-thrown after release so structured concurrency still
        // unwinds; other failures are logged and the hold is released as cancelled.
        try {
            if (!audioFeedbackRenderer.render(response, requestId = renderRequestId)) {
                gracePeriodSignal.releaseUnhandedOffHold(renderRequestId, cancelled = true)
            }
        } catch (cancellation: kotlinx.coroutines.CancellationException) {
            gracePeriodSignal.releaseUnhandedOffHold(renderRequestId, cancelled = true)
            throw cancellation
        } catch (failure: Exception) {
            Timber.w(failure, "[VoicePipeline] render failed")
            gracePeriodSignal.releaseUnhandedOffHold(renderRequestId, cancelled = true)
        }
    }

    /**
     * THE LIFECYCLE SEAM, reporting THIS service's own authority:
     * `startedOrStarting` covers the readiness window, and `stopPipeline` returns a job that
     * completes only after the pipeline has finished tearing down.
     */
    internal val lifecycle: VoiceServiceLifecycle by lazy {
        VoiceServiceLifecycle.FromServiceState(
            startedOrStarting = { engineStart.startedOrStarting },
            scope = object : VoiceServiceLifecycle.LifetimeScope {
                override val isActive get() = serviceScope.coroutineContext[Job]?.isActive == true
            },
            startPipeline = { startVoiceControl() },
            stopPipeline = { stopVoiceControl() },
        )
    }

    /**
     * A failed attempt's record names the surface it was tried on. Watching availability alone (not
     * the mode combine) means a route leaving that surface is noticed even when the mode never visits
     * Off, so a later return to the same answer is recognised as a new situation rather than the
     * failed one.
     */
    private fun watchOfferedSurface() {
        // ONE WATCHER PER INSTANCE: a start command arriving while the watcher is running is the
        // controller asking again, not a second thing to watch.
        if (offeredSurfaceJob?.isActive == true) return
        offeredSurfaceJob = serviceScope.launch(Dispatchers.Main.immediate) {
            audioRouteMonitor.availability.collect { offered ->
                if (failedAttemptAvailability != null && offered != failedAttemptAvailability) {
                    failedAttemptSurfaceLeft = true
                }
            }
        }
    }

    /** Returns true when a start was accepted; false when one is already running or in flight. */
    private fun startVoiceControl(): Boolean {
        // FINAL SHUTDOWN EXCLUDES NEW STARTS: once teardown has begun, a start
        // must be refused rather than opening a capture the teardown is about to release from under
        // it. The teardown retains its job, so this stays true for the rest of the service's life.
        if (stopInFlightJob != null) {
            Timber.i("Voice control is stopping; refusing a new start")
            return false
        }
        if (engineStart.startedOrStarting) {
            Timber.i("Voice control already started")
            return false
        }
        // A user-driven service start is a fresh start (see resetForUserFreshStart).
        resetForUserFreshStart()

        if (!hasRequiredPermissions()) {
            Timber.w("Missing permissions, stopping")
            stopSelf()
            return false
        }

        try {
            val notification = notificationManager.createDownloadingNotification()
            startForeground(notificationManager.notificationId, notification)
            // Record the playback reference for the lifetime of this capture session, so the
            // signal filter has what the client submitted for playback to correlate against.
            playbackBufferRecorder.start(serviceScope)
            // Only now is the service really running: Android refuses a microphone foreground
            // service started from an ineligible app state, and that refusal throws below.
            voiceControlServiceController.onServiceStarted()
        } catch (e: SecurityException) {
            Timber.e(e, "Cannot start foreground — mic permission not granted")
            stopSelf()
            return false
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            mediaSession = MediaSession(this, "VoiceControl MediaSession")
            mediaSession?.isActive = true
        }

        // Handle models first: defer mode observation until readiness completes.
        // This avoids lazy init on first utterance — the ASR model and the
        // LFM inference runtime are fully prepared before audio capture.
        // ALL-EXIT OWNERSHIP CLEANUP: invokeOnCompletion runs even when the
        // coroutine is cancelled BEFORE its body first runs (a launch finally does not), and the
        // try/catch below covers a launch that fails before the Job exists. Settlement is one-shot
        // in the engine, so every exit path converges on exactly one publication.
        // ADMIT THE START TO THE SHUTDOWN BARRIER. Until now this barrier was only ever
        // CLOSED, never admitted to: `beginStart` had no production caller, so `close()` always
        // returned an empty set and the owned-job join below looped over nothing. A start is the one
        // place the pipeline takes ownership of work, so that is where admission must happen.
        //
        // Admission is refused once a shutdown has closed the barrier. The start must then NOT be
        // created at all: the teardown already owns the shutdown and will not wait for a job that
        // did not exist when it closed. The foreground notification started above is undone the
        // same way every other early refusal in this method undoes it.
        // ADMIT AN OWNERSHIP TICKET BEFORE ANY WORK RUNS. The previous version
        // launched first and admitted afterwards, which had two holes: the body could already be
        // running (and spawning children) before `beginStart` had a chance to refuse, and a start that
        // completed very fast could release its own registration before it was ever inserted,
        // leaving a stale job registered in a barrier that would later "join" it.
        //
        // The ticket is admitted FIRST. Only an admitted ticket gets its gate completed, and the
        // coroutine cannot proceed past that gate, so no work exists before ownership does.
        val startGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val startJob = serviceScope.launch(Dispatchers.IO) {
            // Nothing below runs until admission has been decided.
            startGate.await()
            // TAKE THE PROCESS-WIDE SESSION BEFORE TOUCHING ANY SHARED RESOURCE. A previous
            // instance's teardown may still be releasing the engine or the backend this start is
            // about to use, and its guards are invisible here because they belong to that instance.
            // A refusal is logged distinctly from ordinary busy: the release never finished, so
            // starting would run over half-released resources. Voice stays off, as it does for every
            // other refused start.
            when (val admission = voiceSessionGate.acquire(SESSION_ACQUIRE_TIMEOUT_MS)) {
                is VoiceSessionGate.Admission.TimedOut -> {
                    Timber.w(
                        "Voice control not started: a previous session's release did not finish within %dms",
                        SESSION_ACQUIRE_TIMEOUT_MS,
                    )
                    stopSelf()
                    return@launch
                }

                is VoiceSessionGate.Admission.Acquired -> voiceSession = admission.session
            }
            ensureModelsReady()
            launch(Dispatchers.Main) {
                // ONBOARDING STEP 3 runs only the bundled wake-word stage: the models may not be
                // downloaded yet, and a detection goes to the setup screen — nothing to
                // recognition, routing or the cloud (voice-control-core.md: the step-3
                // `ModelsReady` exception). The collector runs in the service scope, not in the
                // start job: it observes the flow for as long as the service lives.
                val engine = voiceAsrEngine.get()
                engine.onWakeWordHeard = { setupWakeWordRelay.wakeWordHeard() }
                setupListeningJob = setupAllowsListeningCondition.listening
                    .onEach { listening -> applySetupListeningStage(engine, listening) }
                    .launchIn(serviceScope)
            }
            launch(Dispatchers.Main) {
                modeJob = kotlinx.coroutines.flow.combine(
                    listeningModePolicy.mode,
                    audioRouteMonitor.route,
                    // The gate is a third source so a gate transition that leaves the mode `Off` — a
                    // candidate route blocked only by the gate — still re-runs this observer. With
                    // `mode` alone, `Off` is unchanged across such a transition, no emission
                    // arrives, and acquisition is never attempted: the microphone stays shut after
                    // the user starts playback, with nothing to retry it.
                    gate.state,
                    // Recovery from a capture that ended on its own is a signal, not a second
                    // starter: this observer owns engine starts and re-runs on the bump.
                    captureRestartSignal,
                    // Availability is the fourth data source (task #7): it is the enumeration
                    // surface that answers "is an external microphone candidate present". On a
                    // mid-session Bluetooth reconnect, the observed route stays `Unknown` and the
                    // mode stays `Off`, so without watching availability the combine emits nothing,
                    // the Off branch never re-runs, and acquisition never fires — the mic stays
                    // dead until the app restarts. StateFlow only emits on a real change, so this
                    // adds no redundant recomputation.
                    audioRouteMonitor.availability,
                ) { mode, _, _, _, _ -> mode }.onEach { mode ->
                    val route = audioRouteMonitor.route.value
                    // A route change alters the acoustic path, so the recorded reference no longer
                    // describes what reaches the microphone at that delay. Retire it (keeping only
                    // the delay tail) rather than letting a stale reference match later speech.
                    if (route != lastObservedRoute) {
                        if (lastObservedRoute != null) playbackBufferRecorder.retire()
                        lastObservedRoute = route
                    }
                    val micExposure = route.toMicExposure()
                    // Transitions, not repeated evaluations: the gate also emits for changes that
                    // leave this tuple alone (other rule state), and the composite decision — mode,
                    // route, exposure, gate — is what capture depends on. Debug level, and no audio
                    // or transcript content (voice-control-core.md > Privacy and UX).
                    val decision = "mode=$mode route=$route exposure=$micExposure " +
                        "gateAllowed=${gate.state.value.allowed} acquiring=${acquisitionJob != null}"
                    if (decision != lastObserverDecision) {
                        Trace.record(
                            Event(
                                Kind.Eligibility, Reason.Observed, Source.ServiceObserver,
                                generation = gracePeriodSignal.currentGeneration, owner = engineStart.currentSessionId().toLong(), gate = Trace.gateMask(gate.state.value),
                                previousMode = currentMode, mode = mode, previousCapture = engineStart.isStarted,
                                route = route, availability = audioRouteMonitor.availability.value, acquiring = acquisitionJob != null,
                            ),
                        )
                        lastObserverDecision = decision
                        Timber.d("[VoicePipeline] observer: %s", decision)
                    }
                    // WHICH SURFACE KEEPS AN ACQUISITION ALIVE IS A SEPARATE QUESTION FROM WHAT ROUTE
                    // IS OBSERVED. `availability` is the enumeration-based surface: it answers "is the
                    // candidate still present, or has it become the selected external microphone", which
                    // is what a pending acquisition needs. `route` is the OBSERVATION and stays Unknown
                    // without one; reading it here would either abort a succeeding acquisition or force
                    // the observation to carry availability, which is the inference the availability-vs-acquisition fix removed.
                    // RULE 2, COALESCING: a gate going Blocked while an attempt is in flight
                    // is a trigger consumed by the in-flight guard — remember it, so the
                    // attempt's end can re-run the decision once. Other mid-attempt emissions
                    // are not triggers (device-set changes are covered by the start-availability
                    // record; the attempt itself perturbs the observed route).
                    if (acquisitionJob != null && !gate.state.value.allowed) {
                        gateBlockedDuringAttempt = true
                    }
                    // RULE (voice-control-core.md > Route acquisition, merged main): a device
                    // trigger is the USER'S devices connecting or disconnecting — never the
                    // availability answer our own acquire and release toggle. And a blocker
                    // clearing is the gate's Blocked -> Allowed transition, not any emission
                    // while blocked. Both re-arm the restart budget.
                    // SETTLE RULE (voice-control-core.md > Restart budget): the input
                    // identity is the SET of eligible input devices by device ID — sorted,
                    // outputs excluded, order-insensitive. A callback re-arms the restart
                    // budget only when ALL THREE hold on it: it changed from the last observed
                    // input set, it is non-empty (a settled usable input set — our own release
                    // blips the enumeration and the empty mid-blip identity is not settled),
                    // and it differs from the input set capture died on (a return to the death
                    // inputs is not a change). An output-only callback and a same-type
                    // replacement are handled exactly by this: outputs are not part of the
                    // identity; a same-type replacement changes the ID set. Implemented in the
                    // trigger rule, not by suppressing events.
                    val inputIdentity = audioRouteMonitor.connectedInputIdentity()
                    if (inputIdentity != lastConnectedInputIdentity) {
                        lastConnectedInputIdentity = inputIdentity
                        if (inputIdentity.isNotBlank() && inputIdentity != deviceIdentityCaptureDiedOn) {
                            captureRestartBudget.rearm()
                            clearPendingRestart()
                        }
                    }
                    val gateAllowed = gate.state.value.allowed
                    if (lastGateAllowedSeenByObserver == false && gateAllowed) {
                        captureRestartBudget.rearm()
                        clearPendingRestart()
                    }
                    lastGateAllowedSeenByObserver = gateAllowed
                    if (!audioRouteMonitor.availability.value.keepsPendingAcquisition()) {
                        acquisitionJob?.cancel()
                        acquisitionJob = null
                    }
                    when (mode) {
                        ListeningMode.Off -> {
                            // Re-read eligibility: a queued Off emission is not itself a blocker.
                            // Grace selects a listening mode and never contributes capture context.
                            val gateState = gate.state.value
                            if (!gateState.allowed ||
                                audioRouteMonitor.availability.value.toMicExposure() != MicExposure.Isolated
                            ) {
                                gracePeriodSignal.onCaptureDisallowed()
                            }
                            // A gate loss, route change, or Off can arrive while a start is
                            // still suspended in ensureReady(); the acquisition caller clears
                            // its own job before that suspension, so nothing else can cancel
                            // it. A start suspended in ensureReady() posts StartRequested
                            // AFTER this; the owner's start transition refuses it there, so
                            // no supersede signal is needed.
                            // The user turning voice control off is a fresh start, not a retry: clear
                            // the automatic-restart cap so re-enabling it can capture again.
                            if (gate.state.value.rules[EnabledByUserCondition.ID] is VoiceControlRuleState.Blocked) {
                                resetForUserFreshStart()
                            }
                            // THE GATE GOING BLOCKED CLEARS A FAILED ATTEMPT (core
                            // voice-control-core.md > Route acquisition): any blocker clearing is a
                            // new trigger, so a later Allowed state may attempt again. While the
                            // gate is Allowed a rule change is not a trigger, and the record stays.
                            if (!gate.state.value.allowed) {
                                failedAttemptAvailability = null
                                failedAttemptSkipLogged = false
                                // A refusal recorded while the gate was open describes no
                                // longer: the blocker clearing is the new trigger.
                                startRefusedWhileAcquiring = false
                            }
                            // An availability change itself is a new trigger: the failed attempt
                            // was recorded against the OLD availability, so a different answer
                            // (device set changed) may be acquired again.
                            if (audioRouteMonitor.availability.value != failedAttemptAvailability) {
                                failedAttemptAvailability = null
                                failedAttemptSkipLogged = false
                            }
                            if (engineStart.startedOrStarting) {
                                // Eligibility stops are delivered in Starting too: a gate
                                // closing while an engine is starting must stop it —
                                // the attach callback that would otherwise stop it need never
                                // arrive. The started read is BEFORE the post (no owner-state
                                // read after posting); the stop carries only the reason and the
                                // OWNER'S TABLE decides the effects — the live-only log runs in
                                // the Live row, never from the caller.
                                // One snapshot: rules must be read once so the log and the
                                // user-requested check describe the same evaluation.
                                val wasLive = engineStart.isStarted
                                val rules = gate.state.value.rules
                                val blockedRules = rules
                                    .filter { it.value !is VoiceControlRuleState.Allowed }
                                // The resumption flag (CaptureResumption) reads logUserRequested
                                // at the stop table: a stop the user caused must not mark one.
                                // Help & feedback taking the mic for the keyboard is also the
                                // user's own doing, so its stop logs INFO with no resumption.
                                val isUserRequested = blockedRules.keys.any {
                                    it == EnabledByUserCondition.ID || it == NotYieldingMicCondition.ID
                                }
                                engineStart.stop(
                                    EngineSessionLifecycle.StopReason(
                                        EngineSessionLifecycle.StopReason.Kind.Eligibility,
                                        logReasons = if (wasLive) joinedBlockedReasons(rules) else null,
                                        logUserRequested = isUserRequested,
                                    ),
                                )
                            } else if (!acquireExternalMicrophoneIfCandidate() &&
                                !captureWasEverActive && !acquisitionLogged
                            ) {
                                // Capture never started — log once, not on every recomputation
                                acquisitionLogged = true
                                val gateState = gate.state.value
                                val reasons = joinedBlockedReasons(gateState.rules)
                                Timber.i(
                                    "mic_acquisition_skipped: reasons=%s setup=%b conflicts=%b context=%b micExposure=%s route=%s mode=%s priorCaptureActive=false",
                                    reasons,
                                    gateState.setupPassed,
                                    gateState.conflictsPassed,
                                    gateState.contextPassed,
                                    micExposure,
                                    route,
                                    mode,
                                )
                            }
                            // else: was Off before, still Off — skip (reactive recomputation)
                            currentMode = ListeningMode.Off
                            updateListeningState()
                        }

                        ListeningMode.Continuous, ListeningMode.WakeWord -> {
                            captureWasEverActive = true
                            // Track the mode the engine is actually running in and drive the media
                            // session from it. Leaving the cache at the previous value skipped the
                            // switch back to wake-word when grace expired, so commands stayed
                            // accepted without a wake word.
                            if (engineStart.isStarted) {
                                if (mode != currentMode) {
                                    voiceAsrEngine.get().updateListeningMode(mode)
                                    // Keep the wake-word hint accurate as grace opens/expires
                                    val notification = notificationManager.createListeningNotification(
                                        wakeWordRequired = mode == ListeningMode.WakeWord,
                                    )
                                    notificationManager.notify(notification)
                                }
                                currentMode = mode
                                updateListeningState()
                            } else {
                                // THE OBSERVER NEVER LAUNCHES STARTS: it posts the
                                // active mode to the owner. The owner admits from Idle only —
                                // spending the restart credit and launching THE one start job
                                // (readiness, then the native start) — and a post while Starting
                                // or Live just updates the pending mode. One attempt exists by
                                // construction; an eligibility change posts a stop that cancels
                                // the readiness job and runs the Starting row.
                                engineStart.requestStart(mode)
                            }
                        }
                    }
                }.launchIn(serviceScope)
            }
        }
        // ADMIT FIRST, THEN UNBLOCK. Registration and release are both installed BEFORE the gate
        // opens, so there is no window in which the work runs unowned or releases itself before it
        // was ever registered. If a shutdown closed the barrier meanwhile, the work is never
        // unblocked at all: the coroutine is cancelled while still suspended on the gate.
        if (!shutdownBarrier.beginStart(listOf(startJob))) {
            Timber.i("Voice control is stopping; refusing a new start")
            startJob.cancel()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return false
        }
        // REGISTER THE RELEASE ONLY AFTER ADMISSION SUCCEEDED. It used
        // to be installed BEFORE beginStart, so if the parent scope was already cancelled the job's
        // completion could fire first: release() ran for a job that had not been registered yet, and
        // beginStart then registered it into a set nothing would ever clear — a stale registration
        // the teardown would later wait on. Release now only exists for an admitted job.
        //
        // A job that completed between beginStart and this point is handled by releasing immediately
        // rather than relying on a callback that has already fired.
        if (startJob.isCompleted) {
            shutdownBarrier.release(listOf(startJob))
        } else {
            startJob.invokeOnCompletion { shutdownBarrier.release(listOf(startJob)) }
        }
        startGate.complete(Unit)

        Timber.i("Voice control service started, observing listening mode")
        return true
    }

    /** The last stage-only answer the setup listener read; null before the first reading. */
    private var lastStageOnly: Boolean? = null

    /**
     * ONBOARDING STEP 3 → 4: the engine runs the bundled wake-word stage alone on step 3 (the
     * models may not be downloaded yet), and that backend was chosen when the session started.
     * The gate allows listening on both steps, so nothing else restarts the engine when the
     * setup flow reaches step 4 — the session would keep the stage-only backend, whose
     * `transcribe` fails every utterance. Leaving step 3 stops the session, runs the model
     * readiness the step-3 start skipped ([ensureModelsReady]: select and wire the real backend,
     * or stop the service when the models are not verified ready), and nudges the mode observer:
     * the next start needs the models again and [runStartReadiness] picks the real backend.
     */
    private suspend fun applySetupListeningStage(engine: VoiceAsrEngine, listening: SetupListening) {
        val stageOnly = listening.runsWakeWordStageOnly
        engine.wakeWordStageOnly = stageOnly
        val was = lastStageOnly
        lastStageOnly = stageOnly
        if (was != true || stageOnly) return
        Timber.i("[VoicePipeline] setup left step 3: restarting capture on the full pipeline")
        val wasRunning = engineStart.startedOrStarting
        if (wasRunning) {
            engineStart.stop(EngineSessionLifecycle.StopReason(EngineSessionLifecycle.StopReason.Kind.Intentional))
        }
        ensureModelsReady()
        if (wasRunning) nudgeCaptureRestart()
    }

    private suspend fun ensureModelsReady() {
        Timber.i("Ensuring models")

        // ONBOARDING STEP 3 runs on the bundled wake-word stage alone: the download may still be
        // in progress, so neither the models nor the intent router it would load are required.
        if (setupAllowsListeningCondition.listening.value.runsWakeWordStageOnly) {
            Timber.i("Setup step 3: wake-word stage only; not waiting for models")
            return
        }

        val backend = asrBackendSelector.select()
        if (backend == null) {
            Timber.w(
                "[VoicePipeline] ASR locale unsupported (lang=%s); stopping",
                asrBackendSelector.resolvedLanguage(),
            )
            serviceScope.launch(Dispatchers.Main) { stopSelf() }
            return
        }
        Timber.i("Selected ASR backend: %s", backend::class.simpleName)

        // THE DOWNLOAD IS NOT OURS ANYMORE (Onboarding): it runs in ModelDownloadService from
        // first launch, independent of listening. The service only consumes its verified
        // result; a listening request before the download finished is blocked, not downloaded.
        // AWAITS the first disk check: a listening start seconds after
        // process start waits for the verification, it does not read NotStarted and stop.
        val decision = au.com.shiftyjelly.pocketcasts.voicecontrol.download.ModelReadinessGate
            .decideFor(modelDownloadController)
        when (decision) {
            is au.com.shiftyjelly.pocketcasts.voicecontrol.download.ModelReadinessGate.Decision.Admit -> Unit

            is au.com.shiftyjelly.pocketcasts.voicecontrol.download.ModelReadinessGate.Decision.Block -> {
                Timber.w("[VoicePipeline] models not ready (%s); stopping", decision.reason)
                serviceScope.launch(Dispatchers.Main) { stopSelf() }
                return
            }
        }

        wireBackend(backend, backend.requiredModel)
        // The backend outlives individual listening sessions: the engine keeps it warm across
        // stop/start (releasing it there would force a model reload on every resume), so the
        // service holds it and releases it once, in teardown.
        wiredBackend = backend

        if (backend.ensureReady().isFailure) {
            Timber.e("Backend not ready")
            serviceScope.launch(Dispatchers.Main) { stopSelf() }
            return
        }

        Timber.i("Models verified ready, initializing intent router")
        val routerResult = voiceRecognizer.ensureReady()
        if (routerResult.isFailure) {
            Timber.e(routerResult.exceptionOrNull(), "Intent router initialization failed")
            serviceScope.launch(Dispatchers.Main) { stopSelf() }
            return
        }
        Timber.i("Intent router initialized")

        // THE PRODUCTION COMPOSITION CALL, installed once the router is ready and the sink is live.
        // Before this, a dialog's abandoned request kept its prepared turn: nothing was told to forget
        // it, so a later dispatch naming a finished request could be admitted as a retry of work that
        // is done.
        voicePlaybackIntentExecutor.bindDialogAbandonment(voiceDialogManager)

        // THE PRODUCTION RECEIVER for a failed release. The hook existed with nothing bound to it, so a
        // release failure was logged and otherwise invisible -- and a release that fails leaves the
        // prepared turn retained for the life of the process. The session owner is where that is
        // visible, because the session is what the retention belongs to.
        voicePlaybackIntentExecutor.onRetirementFailure = { logical, cause ->
            Timber.w(cause, "[VoiceControl] releasing the turn retained for %s failed", logical)
        }

        // EVERY WAY A WINDOW ENDS RETIRES WHAT IT WAS HOLDING -- privacy close, route change, or the
        // timeout -- because retryability is about the window, not about why it closed. Binding it here
        // rather than at each closing site is what keeps the rule in one place.
        gracePeriodSignal.onWindowEnded = { ended ->
            val retired = voicePlaybackIntentExecutor.endWindow(ended)
            if (retired.isNotEmpty()) {
                Timber.i("[VoiceControl] window %d ended, retired %d prepared turn(s)", ended, retired.size)
            }
        }

        // THE CONVERSATION ENDED, SO ITS PENDING CONFIRMATION ENDS TOO: a confirmation lasts only as
        // long as the voice conversation (voice-intents.md > Multi-turn and Confirmation), so a
        // later conversation's unrelated "yes" can never confirm it. No timer; the grace period is
        // the lifetime. NOT on a wake word spoken during the window: it only resets the timer and
        // the conversation continues, so "Auris, yes" answers the pending confirmation. That is
        // why this is bound to the grace-period CLOSE (timeout, route change, capture disallowed)
        // rather than to onWindowEnded, which also reports a replaced window.
        gracePeriodSignal.onGracePeriodClosed = { closed ->
            if (this::pendingConfirmations.isInitialized && pendingConfirmations.cancel() != null) {
                Timber.i("[VoiceControl] grace period %d closed, pending confirmation cancelled", closed)
            }
        }

        Timber.i("Voice control models ready")
    }

    /**
     * P1: wiring hands each backend WHAT IT NEEDS TO RUN, plus — where the
     * bytes were verified — the manifest identity that verification already produced. The lookup
     * reuses ModelManager's cache predicate and MAY hash a cached artifact, which is why its only
     * caller is [ensureModelsReady] — reached from the start job launched on `Dispatchers.IO`
     * above the admission gate — never the main/audio thread. No backend is refused for anything
     * but its own readiness.
     */
    private fun wireBackend(
        backend: au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackend,
        spec: au.com.shiftyjelly.pocketcasts.voicecontrol.asr.ModelSpec,
    ) {
        val modelDir = java.io.File(filesDir, spec.targetDir)
        if (backend is SenseVoiceBackend) {
            backend.setModelDir(modelDir)
        }
        if (backend is CanaryFlashBackend) {
            backend.setModelDir(modelDir)
        }
        Timber.i("ASR model ready")
    }

    /**
     * THE OWNER'S ADMISSION (Main, from Idle only): shutdown/gate rechecks and the restart-budget
     * decision — the credit is spent HERE, at admission — then the launch of THE one start job.
     * The collector never launches starts, so two active-mode emissions cannot overlap: while a
     * session exists the owner only updates the pending mode.
     */
    private fun admitStart(session: EngineSessionLifecycle.Session): Job? {
        // Final shutdown excludes every engine start: a session admitted while teardown begins
        // would open a capture the teardown is about to release from under it.
        if (stopInFlightJob != null) {
            Timber.i("[VoicePipeline] stopping; refusing to start the engine")
            return null
        }
        if (!gate.state.value.allowed) {
            Timber.i("[VoicePipeline] engine not started: gate no longer allows capture")
            return null
        }
        if (!captureRestartBudget.allows()) {
            Timber.w("[VoicePipeline] start skipped: automatic restart withheld")
            return null
        }
        // ONE place decides whether this run IS the granted automatic restart (the credit is
        // spent when beginAutomaticRestart returns true). A granted restart still waiting on its
        // acquisition must not start the engine: the recovery nudge can run BEFORE the route
        // re-flips (the release is still settling), and a start then either fails for lack of a
        // stream or opens capture on the released routing — which dies at once and muddies the
        // restart accounting. The acquisition path brings the decision back here.
        val spendingRestart = beginAutomaticRestart(audioRouteMonitor.route.value)
        spentRestartSessionId = if (spendingRestart) session.id else null
        val waitingOnAcquisition = pendingAutomaticRestart && !spendingRestart
        if (waitingOnAcquisition) {
            scheduleReconfirmationBoundTimer()
            return null
        }
        return serviceScope.launch {
            try {
                runStartReadiness(session, spendingRestart)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                // A readiness throw is a failed start: settle it THROUGH THE OWNER, whose
                // Starting row releases what admission opened.
                Timber.e(t, "[VoicePipeline] engine not started: readiness failed")
                readinessFailed(session, spendingRestart)
            }
        }
    }

    /** The one start job's readiness phase, off Main. Posts back to the owner when done. */
    private suspend fun runStartReadiness(session: EngineSessionLifecycle.Session, spendingRestart: Boolean) {
        // ONBOARDING STEP 3: only the bundled wake-word stage runs, so the downloaded models are
        // not needed — the pipeline starts on the always-ready stage-only backend, and the engine
        // drops every utterance in the wake-word stage (voice-control-core.md: the step-3
        // `ModelsReady` exception).
        if (setupAllowsListeningCondition.listening.value.runsWakeWordStageOnly) {
            engineStart.postReady(session, au.com.shiftyjelly.pocketcasts.voicecontrol.setup.WakeWordStageOnlyBackend.instance)
            return
        }
        val backend = asrBackendSelector.select()
        if (backend == null) {
            Timber.w("[VoicePipeline] ASR locale unsupported — refusing to start engine")
            readinessFailed(session, spendingRestart)
            return
        }
        // Prepare the model before telling the user we are listening. The engine also checks
        // this (it refuses to run a pipeline that would only ever return empty results), but by
        // then the listening earcon and notification have already gone out, leaving the user
        // told "listening" with a microphone that never opens.
        if (backend.ensureReady().isFailure) {
            Timber.e("[VoicePipeline] engine not started: ASR backend not ready")
            readinessFailed(session, spendingRestart)
            return
        }
        // READY: hand the decision back to the owner. The backend TRAVELS WITH THE TICKETED
        // EVENT, so a cancelled or superseded readiness cannot overwrite a successor's choice —
        // the ticket check drops the whole event.
        engineStart.postReady(session, backend)
    }

    /**
     * The session whose admission SPENT the restart credit. If its native start then fails, the
     * failure is the restart failing — logged once, at the owner's single release site.
     */
    @Volatile
    private var spentRestartSessionId: Int? = null

    /** A readiness failure ends the attempt; the owner's Starting row releases what was opened. */
    private fun readinessFailed(session: EngineSessionLifecycle.Session, spendingRestart: Boolean) {
        if (spendingRestart) {
            // voice-control-core.md > Microphone lifecycle logging: the restart was attempted
            // and failed to start. The link is CLEARED here so the owner's release seam —
            // which reads the same link — does not log the same withheld restart a second time.
            logWithheldIfRestart(session)
        }
        engineStart.postEnded(session)
    }

    /**
     * THE OWNER'S NATIVE START (Main, after readiness): gate and shutdown rechecks (time has
     * passed during readiness), eligibility, stream confirmation, engine start. Returns the
     * engine job, or null when refused or throwing — the attempt opened a stream, so the OWNER
     * releases it. This function itself releases NOTHING (one cleanup site).
     */
    private fun beginEngine(session: EngineSessionLifecycle.Session, backend: AsrBackend): Job? {
        try {
            return beginEngineChecked(session, backend)
        } catch (e: Exception) {
            logWithheldIfRestart(session)
            throw e
        }
    }

    /** The restart failed to start: logged exactly once, at the attempt that spent the credit. */
    private fun logWithheldIfRestart(session: EngineSessionLifecycle.Session) {
        if (spentRestartSessionId == session.id) {
            spentRestartSessionId = null
            // voice-control-core.md > Microphone lifecycle logging: the restart was attempted
            // and failed to start.
            Timber.e("[VoicePipeline] mic_restart_withheld: reason=start_failed ran_ms=0")
        }
    }

    private fun beginEngineChecked(session: EngineSessionLifecycle.Session, backend: AsrBackend): Job? {
        // RECHECK SHUTDOWN: readiness suspended, so teardown may have begun meanwhile and would
        // release the backend this start is about to use.
        if (stopInFlightJob != null) {
            Timber.i("[VoicePipeline] engine not started: teardown began while readying")
            logWithheldIfRestart(session)
            return null
        }
        // RECHECK THE GATE: readiness suspended, so eligibility may have closed meanwhile. The
        // observer's Stop may still be pending (queued behind this Ready), so admission's check
        // is not enough: the native start must not open capture after eligibility has closed.
        if (!gate.state.value.allowed) {
            Timber.i("[VoicePipeline] engine not started: eligibility closed during readiness")
            logWithheldIfRestart(session)
            return null
        }
        // Route eligibility. An Isolated route is directly eligible; a candidate route is
        // eligible once acquisition has opened and confirmed its stream, because the (debounced)
        // route monitor can still report BluetoothA2dpOnly at this point. The opened stream is
        // confirmed below, so anything else fails closed there.
        if (audioRouteMonitor.route.value.toMicExposure() != MicExposure.Isolated &&
            !routeAcquisition.hasConfirmedStream
        ) {
            Timber.i("[VoicePipeline] engine not started: route is not an isolated headset")
            logWithheldIfRestart(session)
            return null
        }
        // Every capture start confirms the device the stream selected, not only acquisition.
        // The route classification can be wrong (an enumerated BLE input is not a selected
        // one), and native start must never open-and-start an unconfirmed stream: the opened
        // stream is the authority. Fails closed.
        if (!routeAcquisition.confirmCaptureStream()) {
            Timber.e("[VoicePipeline] engine not started: selected device is not an external microphone")
            // A refusal while an acquisition attempt is in flight is not final: the attempt's
            // routing stays (the refused start owns none of it -- see RouteAcquisition.release),
            // and its completion is what makes the stream openable. The observer is not re-run
            // by the confirm's publish when the route already read Headset (the broadcast that
            // brought the mode here), so remember the refusal for the confirmation to re-drive.
            if (acquisitionJob != null) startRefusedWhileAcquiring = true
            logWithheldIfRestart(session)
            return null
        }
        val attachment = try {
            // RECORD_AUDIO and FOREGROUND_SERVICE_MICROPHONE are checked by
            // hasRequiredPermissions() once, when the service is admitted: onStartCommand
            // refuses the start without them, and automatic restarts reuse the
            // already-admitted service. The engine's @RequiresPermission annotation cannot
            // see that check across the lifecycle boundary.
            @android.annotation.SuppressLint("MissingPermission")
            voiceAsrEngine.get().start(
                backend = backend,
                audioRoute = audioRouteMonitor.route.value,
                // THE OWNER'S CURRENT MODE: admission may have been superseded by a newer
                // active mode while readiness ran.
                listeningMode = session.mode,
                playbackBufferProvider = playbackBufferRecorder::reference,
                // The onset gate judges RENDERED audio: what has sounded, per the render
                // timestamp — never queued PCM. Before the first valid timestamp (or when
                // nothing can be said) the unpositioned window is the honest fallback: samples
                // for offset matching, no claimed time.
                onsetReferenceProvider =
                au.com.shiftyjelly.pocketcasts.voicecontrol.engine.OnsetReferenceProvider {
                    playbackBufferRecorder.renderedReference()
                        ?: playbackBufferRecorder.window()
                },
                micExposureProvider = { audioRouteMonitor.route.value.toMicExposure() },
                // THE SHARING ROUTE IDENTIFICATION (the Voice Sharing spec), resolved per start from the
                // live capture input; frozen onto the capture context at segment start.
                routeShareable = audioRouteMonitor.identifiesShareableInput(),
                onIntent = { intent, token, requestId -> handleIntent(intent, token, requestId) },
                onTerminated = { engineStart.postEnded(session) },
                // NATIVE ATTACH POSTS INTO THE OWNER, in the order it happened and BEFORE the
                // attachment is reported complete: an Ended queued after this is a death with
                // accounting, never a failed start.
                onAttached = { engineStart.postAttached(session) },
            )
        } catch (e: Exception) {
            // The engine did not take the stream. NO release here (one cleanup site): the
            // exception reaches the owner, whose refusal row releases the stream and route.
            Timber.e(e, "[VoicePipeline] engine start failed")
            throw e
        }
        // The spent-restart link survives until Live (a pending attach can still fail later);
        // publishLive clears it.
        // The native attach path posts Attached; the caller does NOT await the attachment and
        // does NOT stop the engine on resume — the owner owns every cancellation and release
        // decision for this session, so a late caller cannot stop its successor.
        return attachment.session
    }

    /**
     * THE OWNER'S LIVE PUBLICATION (Main): the stream is handed off at the Attached transition,
     * and the start clock, capture state, cue, notification and trace happen ONLY inside this
     * transition — never from a caller acting on a guess.
     */
    private fun publishLiveCapture(session: EngineSessionLifecycle.Session) {
        // The engine owns the confirmed stream from here; release() must not close it.
        routeAcquisition.handOffStream()
        val automaticResume = captureResumption.suppressesCue()
        // THE OWNER'S PUBLICATION OF "CAPTURE IS RUNNING" AND THE MODE: the mode reads
        // WakeWord/Continuous whenever the route is eligible, including when a start fails, so
        // settings must not equate the two. Written here, in the Live transition, never by the
        // caller.
        captureStateHolder.update(true)
        // THE PUBLISHED MODE IS THE OWNER'S SESSION MODE — the same value the native start
        // received. A mode that posted while the engine was mid-start reached the session but
        // not the engine, so it is applied to the live engine here, before publication: cue,
        // notification and engine all agree on one mode.
        val mode = session.mode
        if (mode != currentMode) voiceAsrEngine.get().updateListeningMode(mode)
        val previousMode = currentMode
        currentMode = mode
        updateListeningState()
        // A job that already finished between the attach post and this publication must not
        // tell the user we are listening: skip the cue and the notification, the Ended
        // transition that follows clears capture and accounts for the death.
        val jobAlive = session.job?.isActive == true
        if (jobAlive) {
            // Only when the microphone opens where the user cannot see it: the decision is
            // shouldPlayListeningStartCue in ListeningModePolicy. The predicate it calls is
            // covered in ListeningModePolicyTest.
            if (shouldPlayListeningStartCue(mode, gate.state.value.rules, automaticResume)) {
                audioFeedbackRenderer.playEarcon(EarconId.LISTENING_START)
            }
            val notification = notificationManager.createListeningNotification(
                wakeWordRequired = mode == ListeningMode.WakeWord,
            )
            notificationManager.notify(notification)
        }
        Trace.record(
            Event(
                Kind.Capture, Reason.CaptureStarted, Source.ServiceObserver,
                generation = gracePeriodSignal.currentGeneration, owner = session.id.toLong(), gate = Trace.gateMask(gate.state.value),
                previousMode = previousMode, mode = mode, previousCapture = false, capture = true,
                route = audioRouteMonitor.route.value, availability = audioRouteMonitor.availability.value,
            ),
        )
        captureResumption.onCaptureLive()
        Timber.i("[VoicePipeline] engine started mode=%s", mode)
    }

    /**
     * Runs serialized on Main for every session the actor reports Ended with accounting (a
     * death: Live->Ended, or died at the commit boundary after attachment). Intentional stops
     * and failed starts never reach here — the stop path and the start-failure path own their
     * own logging. An event that lands after teardown cancelled the scope is dropped with it.
     */
    private fun processSessionEnded(session: EngineSessionLifecycle.Session, ranForMs: Long) {
        // Budget the automatic restarts before anything releases routing: the release fires
        // selection callbacks that re-enter acquisition and the start path, and they consult the
        // same budget. ran_ms measures from the OWNER's attach transition: an
        // attach-then-die loop counts as fast deaths and the budget withholds the restart,
        // instead of reading the previous capture's clock and granting forever.
        // Record what capture died on BEFORE anything releases routing: the release's transient
        // enumeration blip must not count as the death identity.
        deviceIdentityCaptureDiedOn = audioRouteMonitor.connectedInputIdentity()
        captureResumption.onCaptureEnded()
        captureRestartBudget.onTerminated(ranForMs)
        pendingAutomaticRestart = captureRestartBudget.allows()
        if (!captureRestartBudget.allows()) {
            // voice-control-core.md > Microphone lifecycle logging: ERROR, with the end reason
            // and how long the capture had run.
            Timber.e("[VoicePipeline] mic_restart_withheld: reason=self_ended ran_ms=%d", ranForMs)
        }
        // A runtime stop, not a user request: the spec requires `mic_capture_stopped` at ERROR with
        // the runtime reason `capture_failure`, so lifecycle monitoring sees it.
        logCaptureStopped(REASON_CAPTURE_FAILURE, isUserRequested = false)
        Trace.record(
            Event(
                Kind.Capture, Reason.PipelineTerminated, Source.CapturePipeline,
                generation = gracePeriodSignal.currentGeneration, owner = session.id.toLong(), gate = Trace.gateMask(gate.state.value),
                previousMode = currentMode, mode = ListeningMode.Off, previousCapture = false, capture = false,
            ),
        )
        clearCaptureState()
        recoverCapture()
    }

    /**
     * Capture ended without the gate asking it to — an AAudio disconnect, a backend failure. The
     * mode was not re-evaluated, so nothing else would re-run the observer: nudge it, if the rate
     * cap still allows a restart, and it starts capture again on its own sequential turn.
     *
     * The nudge goes to the observer rather than starting the engine here: it is the single owner
     * of engine starts, so a recovery cannot race an in-flight start that is still suspended.
     */
    private fun recoverCapture() {
        if (!captureRestartBudget.allows()) return
        nudgeCaptureRestart()
    }

    /**
     * The restart is granted but waits on acquisition re-confirmation, which only the
     * route/availability emissions that follow can bring. If the platform tore the link down
     * before our release, those emissions never come; bound the wait and fall back to
     * attempting the start. The bound counts from the FIRST wait: relaunching on every observer
     * run would let a stream of non-confirming emissions push expiry back indefinitely, which
     * is no bound at all.
     */
    private fun scheduleReconfirmationBoundTimer() {
        if (reconfirmationTimer?.isActive == true) return
        reconfirmationTimer = serviceScope.launch {
            delay(restartReconfirmationBoundMs)
            if (!pendingAutomaticRestart || !gate.state.value.allowed) {
                return@launch
            }
            Timber.w(
                "[VoicePipeline] restart re-confirmation timed out after %d ms; attempting start",
                restartReconfirmationBoundMs,
            )
            restartReconfirmationExpired = true
            nudgeCaptureRestart()
        }
    }

    /**
     * ONE place decides whether this observer run IS the granted automatic restart, and spends
     * the credit when it is. True when the caller should treat its start attempt as the
     * restart's outcome: a false start must log `mic_restart_withheld`.
     *
     * A restart for a capture whose routing came from an acquisition only counts once the
     * acquisition has re-opened the stream — earlier the recovery nudge runs while the route
     * still OBSERVES the old headset (the release's debounced refresh has not landed), and
     * spending then would open capture on the released routing: it dies at once and withholds
     * the very restart the spec grants. A capture that needed no acquisition (wired headset,
     * already-isolated input — `acquiredForCapture` was cleared when this capture opened its
     * own stream in [confirmCaptureStream]) restarts at once: nothing has to re-open for it.
     */
    private fun beginAutomaticRestart(route: AudioRoute): Boolean {
        if (!pendingAutomaticRestart) return false
        val reconfirmationExpired = restartReconfirmationExpired
        if (!reconfirmationExpired) {
            if (routeAcquisition.acquiredForCapture && !routeAcquisition.hasConfirmedStream) return false
        }
        // The restart can only begin on a surface the engine can actually start on: an A2DP-only
        // restart once its acquisition has re-opened the stream, or a headset with a microphone
        // (wired, already-isolated input) when the dying capture needed no acquisition. Anything
        // else — Unknown (the release is still settling), NoMic, built-in — is a surface the
        // start would fail on or die on: spending there would withhold the very restart the
        // spec grants. Keep the credit; the route, availability or acquisition emissions that
        // follow bring the decision back here.
        if (!reconfirmationExpired) {
            val startableNow = when (route) {
                is AudioRoute.BluetoothA2dpOnly -> routeAcquisition.hasConfirmedStream
                is AudioRoute.Headset -> route.hasMicrophone
                else -> false
            }
            if (!startableNow) return false
        }
        clearPendingRestart()
        if (!captureRestartBudget.allows()) return false
        captureRestartBudget.onAutomaticRestart()
        return true
    }

    /**
     * Teardown shared by every stop: clear the started state, release acquisition routing, and list
     * the mode as Off. A caller that still holds a running engine stops it first.
     */
    private fun clearCaptureState() {
        captureStateHolder.update(false)
        currentMode = ListeningMode.Off
        routeAcquisition.release()
        updateListeningState()
    }

    /**
     * One `mic_capture_stopped` event for every way an active capture ends. The spec requires the
     * full gate posture, route/exposure, mode and prior capture state, at `ERROR` unless the user
     * directly asked for the stop.
     */
    private fun logCaptureStopped(reasons: String, isUserRequested: Boolean) {
        val gateState = gate.state.value
        val route = audioRouteMonitor.route.value
        val msg = "mic_capture_stopped: reasons=%s setup=%b conflicts=%b context=%b micExposure=%s route=%s mode=%s priorCaptureActive=true"
        if (isUserRequested) {
            Timber.i(msg, reasons, gateState.setupPassed, gateState.conflictsPassed, gateState.contextPassed, route.toMicExposure(), route, currentMode)
        } else {
            Timber.e(msg, reasons, gateState.setupPassed, gateState.conflictsPassed, gateState.contextPassed, route.toMicExposure(), route, currentMode)
        }
    }

    /**
     * THE OFF BRANCH'S CANDIDATE IS AVAILABILITY'S (owner-reported regression, 2026-10-16): the branch
     * fires because `availability` answers `BluetoothA2dpOnly`, but the OBSERVED route is `Unknown`
     * until SCO opens -- and [RouteAcquisition.acquire] refuses any route that is not
     * `BluetoothA2dpOnly`. Passing the observation turned acquisition into a SILENT `NotNeeded`
     * no-op: the microphone never opened and nothing logged. The candidate must reach `acquire` from
     * the same surface that triggered the branch.
     *
     * @return whether an acquisition attempt was started (the caller logs a skip only when it was not).
     */
    internal fun acquireExternalMicrophoneIfCandidate(): Boolean {
        val candidateRoute = audioRouteMonitor.availability.value
        if (candidateRoute !is AudioRoute.BluetoothA2dpOnly) return false
        if (!gate.state.value.allowed) return false
        acquireCandidate(candidateRoute)
        return true
    }

    /**
     * Acquires an external Bluetooth microphone for a candidate route, then starts capture.
     * Acquisition is bounded and cancellable; when it fails or is cancelled no capture runs and
     * routing is released.
     */
    private fun acquireCandidate(route: AudioRoute) {
        if (acquisitionJob != null) return
        // The record refuses a retry only while the surface it names is still the one being
        // offered. A route that left it and came back has crossed an event the recorded failure says
        // nothing about, and the user's devices need not have changed at all — a SCO link dropping
        // and returning leaves the enumerated set identical. Without this the refusal outlives the
        // situation it describes and capture stays off while a usable microphone is available again.
        if (failedAttemptAvailability != null && failedAttemptSurfaceLeft) {
            failedAttemptAvailability = null
            failedAttemptSkipLogged = false
            failedAttemptSurfaceLeft = false
        }
        if (failedAttemptAvailability != null &&
            audioRouteMonitor.availability.value == failedAttemptAvailability
        ) {
            // The observer re-runs this check on every emission while the failed attempt's
            // availability stays recorded; the skip itself is logged once per recorded failure.
            if (!failedAttemptSkipLogged) {
                failedAttemptSkipLogged = true
                Timber.i(
                    "[VoicePipeline] acquisition skipped: a previous attempt already failed against " +
                        "availability=%s with the same gate state; waiting for a new trigger",
                    audioRouteMonitor.availability.value,
                )
            }
            return
        }
        if (!captureRestartBudget.allows()) {
            Timber.w("[VoicePipeline] acquisition skipped: automatic restart withheld")
            return
        }
        Timber.i("[VoicePipeline] acquiring external microphone for route=%s", route)
        // The granted restart's credit is left for the observer's start branch when the
        // acquisition SUCCEEDS (spending here would make that branch see `allows() == false`
        // and never start the engine on the stream just opened). It is spent HERE only when
        // the attempt FAILS: a restart that fails to start must leave the budget withheld,
        // or a failed-start loop would restart forever (onStarted never runs).
        val spendingRestart = pendingAutomaticRestart
        // Rule 2 (one attempt per trigger, mid-attempt triggers coalesced): remember the
        // availability this attempt STARTED against, so a failure records the surface the
        // trigger named — not whatever the device set says after the attempt's timeout.
        val attemptAvailability = audioRouteMonitor.availability.value
        val gateAllows = {
            gate.state.value.allowed && audioRouteMonitor.availability.value.keepsPendingAcquisition()
        }
        var attemptResult: AcquisitionResult? = null
        acquisitionJob = serviceScope.launch {
            try {
                val result = routeAcquisition.acquire(route, gateAllows).also { attemptResult = it }
                // Publish completion before starting the engine: the route monitor will flip to
                // Headset while startEngine() suspends, and the route-change handling must not
                // cancel the engine start as if it were still an acquisition.
                acquisitionJob = null
                when (result) {
                    is AcquisitionResult.Acquired -> {
                        // Publish the confirmed selection into the route state. The device list does
                        // not change when a microphone is selected, so the monitor may still report
                        // BluetoothA2dpOnly; without this the mode never leaves Off.
                        //
                        // Capture is started by the mode observer, the single owner of engine
                        // starts: the published route flips the mode to WakeWord/Continuous and the
                        // observer's startEngine reuses this attempt's already-opened stream.
                        audioRouteMonitor.onExternalMicrophoneConfirmed()
                        // The confirmed publish can carry an UNCHANGED route (the SCO broadcast
                        // fixed the route while this attempt was still waiting for selection),
                        // and StateFlow then drops it: without this the observer never re-runs,
                        // and a restart owed on the just-confirmed surface waits in silence
                        // even though the confirmation arrived. A start REFUSED off that same
                        // broadcast route is the other reader: the observer asked for capture
                        // against this surface, the confirm could not open a stream yet (the
                        // link was not up), and the observer is not re-run by the dropped
                        // publish -- so the confirmation that makes the stream openable must
                        // bring the decision back. Nudged only when one of those two is owed:
                        // every other acquisition already brought the observer its emission.
                        if (pendingAutomaticRestart || startRefusedWhileAcquiring) {
                            startRefusedWhileAcquiring = false
                            nudgeCaptureRestart()
                        }
                        // The gate can block between acquisition's own check and this point. The
                        // stream is still ours until the engine takes it, so release it rather than
                        // leave it live with no consumer.
                        if (!gate.state.value.allowed) {
                            routeAcquisition.release()
                        }
                    }

                    is AcquisitionResult.Failed -> {
                        // Every attempt end must clear the refusal marker (see Cancelled).
                        startRefusedWhileAcquiring = false
                        val gateState = gate.state.value
                        // A failure while the gate is not Allowed was an abandonment, not a
                        // failed attempt: record nothing, the blocker clearing is the trigger.
                        // And when a blocker cleared mid-attempt, do not record either: the
                        // coalesced re-evaluation after the attempt IS the retry that trigger
                        // bought, and recording here would skip it.
                        if (gateState.allowed && !gateBlockedDuringAttempt) {
                            failedAttemptAvailability = attemptAvailability
                            failedAttemptSkipLogged = false
                            failedAttemptSurfaceLeft = false
                        }
                        if (spendingRestart) {
                            captureRestartBudget.onAutomaticRestart()
                            clearPendingRestart()
                            // voice-control-core.md > Microphone lifecycle logging: the
                            // never-started case is withheld with ran_ms 0 and its own reason.
                            Timber.e(
                                "[VoicePipeline] mic_restart_withheld: reason=%s ran_ms=0",
                                result.reason,
                            )
                        }
                        val reasons = joinedBlockedReasons(gateState.rules)
                        Timber.e(
                            "mic_acquisition_skipped: reasons=%s;%s setup=%b conflicts=%b context=%b micExposure=%s route=%s mode=%s priorCaptureActive=false",
                            result.reason,
                            reasons,
                            gateState.setupPassed,
                            gateState.conflictsPassed,
                            gateState.contextPassed,
                            route.toMicExposure(),
                            route,
                            currentMode,
                        )
                    }

                    AcquisitionResult.Cancelled -> {
                        // Every attempt end must clear the refusal marker: otherwise a start
                        // refused during THIS attempt nudges some later, unrelated one.
                        startRefusedWhileAcquiring = false
                    }

                    // A silent NotNeeded is what hid the route/availability divergence: the branch
                    // decided to acquire and acquisition answered "not needed" without a trace.
                    AcquisitionResult.NotNeeded -> {
                        // Every attempt end must clear the refusal marker (see Cancelled).
                        startRefusedWhileAcquiring = false
                        Timber.w(
                            "[VoicePipeline] acquisition not needed for route=%s (availability=%s)",
                            route,
                            audioRouteMonitor.availability.value,
                        )
                    }
                }
            } finally {
                val superseded = acquisitionJob !== null && acquisitionJob !== currentCoroutineContext()[Job]
                if (!superseded) {
                    acquisitionJob = null
                }
                // RULE 2, RE-EVALUATION: a failed or abandoned attempt ends with the decision
                // not re-run by anything else, and a trigger consumed mid-attempt never got its
                // own turn. Re-run the decision ONCE here: if the surface is unchanged the
                // recorded start availability makes the skip fire, so this cannot loop; if the
                // devices changed or a blocker cleared, it is exactly the coalesced attempt.
                gateBlockedDuringAttempt = false
                if (!superseded && attemptResult == null) {
                    // The attempt never completed (cancelled before acquire returned), so its
                    // completion can never re-drive the observer for a refusal this attempt was
                    // remembered to re-drive: the memory would outlive its only reader.
                    startRefusedWhileAcquiring = false
                }
                if (!superseded &&
                    (attemptResult is AcquisitionResult.Failed || attemptResult is AcquisitionResult.Cancelled)
                ) {
                    acquireExternalMicrophoneIfCandidate()
                }
            }
        }
    }

    private fun stopEngine(reason: Reason = Reason.ServiceStopped) {
        clearPendingRestart()
        acquisitionJob?.cancel()
        acquisitionJob = null
        setupListeningJob?.cancel()
        setupListeningJob = null
        // The stage-only flag and the wake-word relay belong to this service's listening session.
        lastStageOnly = null
        if (this::voiceAsrEngine.isInitialized) {
            voiceAsrEngine.get().wakeWordStageOnly = false
            voiceAsrEngine.get().onWakeWordHeard = null
        }
        // THE OWNER DECIDES THE EFFECTS: the stop carries only the reason; the
        // owner's table — keyed on the phase it held — stops the engine, releases the route,
        // logs and traces, and clears capture. The owner is the single engine-stop site.
        engineStart.stop(EngineSessionLifecycle.StopReason(EngineSessionLifecycle.StopReason.Kind.Intentional))
    }

    /** The two diagnostics traces of an engine stop with live capture, over the stop's moment. */
    private fun recordStoppedTraces(reason: Reason, source: Source) {
        val priorMode = currentMode
        val priorOwner = engineStart.currentSessionId().toLong()
        Trace.record(
            Event(
                Kind.Capture, Reason.PipelineTerminated, Source.CapturePipeline,
                generation = gracePeriodSignal.currentGeneration, owner = priorOwner, gate = Trace.gateMask(gate.state.value),
                previousMode = priorMode, mode = ListeningMode.Off, previousCapture = true, capture = false,
            ),
        )
        Trace.record(
            Event(
                Kind.Capture, reason, source,
                generation = gracePeriodSignal.currentGeneration, owner = priorOwner, gate = Trace.gateMask(gate.state.value),
                previousMode = priorMode, mode = ListeningMode.Off, previousCapture = true, capture = false,
            ),
        )
    }

    /**
     * The production command entry point, exposed so a test can drive the real path -- including the
     * grace cleanup that runs after execution, which is the part a throw used to skip.
     */
    internal fun handleIntentForTest(
        intent: au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent,
    ) = handleIntent(intent, null)

    // Returns OWNERSHIP (always true): the dispatcher settles the utterance's no-queue
    // execution signal on every exit, including the debounced-refusal path.
    private fun handleIntent(
        intent: au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent,
        invocationToken: au.com.shiftyjelly.pocketcasts.voicecontrol.engine.VoiceAsrEngine.InvocationToken?,
        // The admitted request id the engine minted for this utterance, so the executor can mark
        // the timing table for the turn the intent belongs to.
        requestId: String? = null,
    ): Boolean {
        // THE OBSERVABLE SEAM: the dispatch lifecycle (debounce settle, invocation-local fact
        // channel, all-exit one-shot settlement) lives in VoiceIntentDispatcher so REAL controls
        // can drive it — overlap→persist, pre-body cancellation, handler throw (spec 250ddcc3).
        intentDispatcher.dispatch(
            scope = serviceScope,
            engine = voiceAsrEngine.get(),
            executor = voicePlaybackIntentExecutor,
            render = { _, response -> audioFeedbackRenderer.render(response) },
            onCommandRecognized = { recognized ->
                gracePeriodSignal.onCommandRecognized(
                    fromGeneration = recognized.windowGenerationOf(),
                )
            },
            intent = intent,
            invocationToken = invocationToken,
            timingRequestId = requestId,
        )
        return true
    }

    private fun updateListeningState() {
        val session = mediaSession ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) return

        when (currentMode) {
            ListeningMode.Continuous -> {
                session.isActive = true
                session.setPlaybackState(
                    PlaybackState.Builder()
                        .setState(PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1.0f)
                        .build(),
                )
            }

            ListeningMode.WakeWord -> {
                session.isActive = true
                session.setPlaybackState(
                    PlaybackState.Builder()
                        .setState(PlaybackState.STATE_PAUSED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0.0f)
                        .build(),
                )
            }

            ListeningMode.Off -> {
                session.isActive = false
            }
        }
    }

    /**
     * Stops the pipeline and returns a job that completes when teardown has REALLY finished
     *. The previous version returned an already-completed job, which told an
     * awaiting caller that children had settled when they had not. This awaits the cancelled
     * children — `modeJob`, the acquisition job and the in-flight start — under `NonCancellable`, so
     * the returned job is a truthful completion signal. `serviceScope` is cancelled first so nothing
     * can be restarted behind the join.
     */
    private fun stopVoiceControl(): Deferred<TeardownResult> {
        // A HELD teardown is RETRIED by its owner (spec d885d207), not joined forever: rechecking the
        // CURRENT state is the only thing that can turn a hold into a release. A running teardown is
        // still joined, and a RELEASED teardown keeps its identity so nothing is freed twice.
        // CONSUME THE DEFERRED'S OWN RESULT. Reading the separate
        // `teardownFailure` field here raced the completion handler that writes it: a re-stop could
        // see `isCompleted == true` while the field still held its previous value, and treat a HELD
        // teardown as a finished, non-retryable one. The record now comes FROM the completed
        // Deferred, so completion and outcome are the same observation.
        stopInFlightJob?.let { existing ->
            if (!existing.isCompleted) return existing
            val failure = settleRecord(existing).failure ?: return existing
            return retryHeldTeardown(failure, existing)
        }
        // ORDERED STOP BEFORE ENGINE CANCELLATION: the engine stop below runs
        // through the owner's stopIntentional — an inline Main transition that processes the
        // queue first, so the cancellation can never observe an intentional stop as a runtime
        // death. Admission stays open: the same instance can be started again.
        // CLOSE THE BARRIER FIRST: from here on no start is admitted, and the returned set is exactly
        // the work this teardown owns. Taking a snapshot and then cancelling would leave a start that
        // landed in between owned by nobody.
        val ownedByShutdown = shutdownBarrier.close()
        Timber.i("Stopping voice control service")
        // CAPTURE THE ROOT NOW, before the cancel below. A child that outlives this call (a job
        // created just before cancellation, or a child of a child) must not be able to make the
        // completion job observe a DIFFERENT root than the one this teardown is cancelling.
        val rootJob = serviceScope.coroutineContext[Job]

        // Cancel, stop, join, then release (reviewers 0bba7db5 + dbde4427).
        // A cancellation REQUEST is not "the users have finished": dispatcher children call
        // Render()/onCommandRecognized and can still be inside them. Releasing the renderer,
        // Recognizer, session or backend before those children have actually finished is
        // Use-after-release, so the releases happen only AFTER the join below.
        // THE SESSION STAYS HELD WHILE THE RELEASES RUN. Marking it before anything is cancelled
        // means a start from another instance waits rather than using resources this teardown is
        // about to free. It is given up only when the completion job below has finished.
        var session = voiceSession
        // One place records what this teardown owns, so the retry and the completion callback agree
        // with the first pass whether the claim came from a start or from this stop itself.
        teardownSession = session
        if (session != null) {
            voiceSessionGate.beginRelease(session)
        }
        modeJob?.cancel()
        setupListeningJob?.cancel()
        playbackBufferRecorder.stop()
        // Engine + capture teardown runs after the cancellation request. It stops the engine's
        // Capture synchronously, but the engine's PROCESSING job lives on the engine's own
        // SupervisorJob+io scope and is only cancelled here, not joined (reviewers 267001c1). That
        // Job is captured below and awaited alongside the service children before any release.
        stopEngine()
        serviceScope.cancel()
        stopSelf()

        // The completion authority, dispatched OUTSIDE the cancelled scope. It joins the root (so
        // every owned child has really finished) and THEN releases the resources those children
        // were using. Its completion therefore means: users finished AND resources released.
        return CoroutineScope(Dispatchers.IO).async {
            withContext(NonCancellable) {
                runCatching { rootJob?.join() }
                    .onFailure { Timber.w(it, "[VoicePipeline] teardown join failed") }
                // JOIN EVERYTHING THE BARRIER RETURNED. The root join covers service children; a job
                // the barrier owned but that is NOT a child of this scope (a start admitted just
                // before the close, work it spawned) would otherwise be left running while the
                // backend is released underneath it — precisely what the barrier exists to prevent.
                ownedByShutdown.forEach { owned ->
                    // A TIMEOUT IS NOT PERMISSION TO RELEASE. This
                    // used to log and carry on toward the releases, so a job the barrier owned could
                    // still be running while the backend was freed underneath it — exactly what the
                    // barrier exists to prevent. An unproven join now becomes a Held teardown; the
                    // resources stay owned rather than being freed on a guess.
                    val wait = runCatching { withTimeout(BARRIER_JOIN_TIMEOUT_MS) { owned.join() } }
                    wait.exceptionOrNull()?.let { error ->
                        Timber.e(error, "[VoicePipeline] barrier-owned job did not finish; holding resources")
                        return@withContext TeardownResult.Held(
                            TeardownFailure(EngineQuiescence.Verdict.JoinFailed(error)),
                        )
                    }
                }
                // The engine's processing jobs are NOT children of the service scope, so they need
                // their own join. SNAPSHOT THEM ONLY NOW, AFTER the service children have finished:
                // the engine's stop() is called from several service children,
                // and a child that ran during this teardown may have cancelled a job that did not
                // exist when the teardown started. Sampling before the join made that job
                // invisible and let the backend be released under it.
                // UNCONDITIONAL FINAL STOP before the snapshot: a child could
                // have left the engine with live work that no earlier stop() cancelled. Stopping
                // here makes that work visible to the snapshot below instead of racing it.
                // FAIL CLOSED (reviewers 1092c632 + 9294defb): a failed final stop, round
                // exhaustion, or anything still unfinished at release time all mean the released
                // resources might still be in use. Only Settled permits release.
                val verdict = EngineQuiescence.settle(
                    stop = { voiceAsrEngine.get().stop() },
                    unfinished = { voiceAsrEngine.get().unfinishedProcessingJobs },
                    join = { job -> job.join() },
                    // JUDGE OWNERSHIP, NOT JUST WHAT COULD BE JOINED: a job
                    // that failed before this snapshot was never in `join`'s path and never judged,
                    // so a pre-snapshot failure could still release as a clean stop.
                    owned = { voiceAsrEngine.get().ownedJobs },
                    // EXPECTED CANCELLATION IS NOT FAILURE: this teardown
                    // cancels these very jobs, so blanket-treating isCancelled as abnormal marked a
                    // normal shutdown as Held. Job exposes no public failure-cause accessor in this
                    // coroutines version, so the service reports abnormal ONLY when the job can be
                    // shown to have failed: an engine job cancelled WITH a non-cancellation cause.
                    // Anything unobservable stays conservative (Held) rather than claiming success.
                    completionCause = { job -> abnormalEngineFinish(job) },
                )
                if (verdict != EngineQuiescence.Verdict.Settled) {
                    // Report the outcome truthfully, without throwing (reviewers 6ce4ad78 + 3104ba44):
                    // A resources-held teardown must not look like a clean one, but throwing from this
                    // Unrouted launch would be an UNCAUGHT exception and could take the process down.
                    // The outcome is returned instead, and recorded for observers.
                    Timber.e("[VoicePipeline] engine not settled ($verdict); skipping resource release")
                    return@withContext TeardownResult.Held(TeardownFailure(verdict))
                }
                // CLOSE THE SESSION'S EARLY CONNECTION. The opener is a @Singleton: without this,
                // an unspent pre-opened socket survives the service stop and sits open in a dead
                // session until the next session's staleness check discards it -- plus the
                // server-side disposal. It runs AFTER every join and the quiescence verdict, not
                // after the root join alone: a barrier-owned job or an engine processing job that
                // still reaches the opener would dial a fresh socket into the @Singleton and the
                // survivor is back. shutdown() itself waits out an in-flight dial under the
                // opener's lock, so this placement covers the last dial and closes it. A Held
                // teardown keeps the socket too: it is holding resources, and this is one of them.
                // Closing once at the session's end is not the per-routing-exit churn the route
                // spec removed.
                runCatching { if (::earlyConnectionOpener.isInitialized) earlyConnectionOpener.shutdown() }
                    .onFailure { Timber.w(it, "[VoicePipeline] early connection shutdown failed") }
                // A START THAT CLAIMED WHILE THIS TEARDOWN WAS JOINING is covered HERE, not by a hook
                // on the start job. The read above happens before the scope is cancelled, so a start
                // still waiting for another holder can claim afterwards; a completion hook would fire
                // on the job's schedule -- before anything here has been released -- and could admit a
                // new start over objects still being freed. Re-reading after the joins, where the
                // cleanup's result is known, gives the release one owner.
                if (session == null) {
                    session = voiceSession
                    teardownSession = session
                    if (session == null) {
                        // NOBODY CLAIMED, SO ASK WHETHER THE SHARED OBJECTS ARE UNOWNED -- without
                        // waiting. If the gate is free this idle stop takes it and releases everything,
                        // recognizer included; leaving them loaded would leak them for the life of the
                        // process. If another instance holds it, the take refuses at once and the
                        // shared objects are left for that holder.
                        val taken = voiceSessionGate.tryAcquire()
                        if (taken is VoiceSessionGate.Admission.Acquired) {
                            session = taken.session
                            teardownSession = taken.session
                        }
                    }
                    session?.let { voiceSessionGate.beginRelease(it) }
                }
                // The releases themselves run on MAIN: the media session and the feedback renderer
                // own Main-confined state (the renderer's scope is Dispatchers.Main.immediate), so
                // touching them from this IO job would be an off-thread release.
                // PRUNE AFTER THE DECISION THAT CONSUMED THE OUTCOMES: the maps
                // must not grow one entry per stop, but pruning before judging would erase the very
                // evidence the verdict depends on.
                runCatching { voiceAsrEngine.get().pruneConsumedBookkeeping(onlyKeep = emptySet()) }
                    .onFailure { Timber.w(it, "[VoicePipeline] bookkeeping prune failed") }
                // The initial release uses the same per-kind tracker as the retry (reviewer
                // A9271b39). It used to release inline, recording nothing, so a retry could not tell
                // Which kinds had already completed and repeated them — a second media-session or
                // Renderer release is destructive. One enforcement point, one record.
                runCatching {
                    withContext(Dispatchers.Main) {
                        releaseResources(TeardownRetry.pendingReleases(ALL_RELEASES, releasedResources), session)
                    }
                }.fold(
                    onSuccess = { TeardownResult.Released },
                    // A THROWING RELEASE IS A HELD TEARDOWN TOO: the outcome is
                    // reported, never thrown out of this unrouted launch.
                    onFailure = { error ->
                        Timber.e(error, "[VoicePipeline] resource release failed")
                        TeardownResult.Held(TeardownFailure(EngineQuiescence.Verdict.AmbiguousRelease(error)))
                    },
                )
            }
        }.also { teardown ->
            stopInFlightJob = teardown
            // GIVE UP THE SESSION ONLY WHEN EVERY RELEASE HAS REALLY HAPPENED. A Held verdict means
            // the shared objects may still be in use, so freeing the gate there would admit a new
            // start over them -- the overlap this gate exists to prevent. The session therefore stays
            // held across a hold, and the retry that finally reaches Released is what frees it. A
            // start arriving in that window is refused and logged, which is the safe outcome: voice
            // being unavailable is recoverable, a use-after-release is not.
            // Record the observed outcome (reviewers 6ce4ad78 + 3104ba44). A resources-held result
            // Keeps the failure visible to status and health surfaces, so a hold is never mistaken
            // For a clean teardown just because nothing threw.
            recordTeardownOutcome(teardown)
            // THE RESULT IS READ FROM THE DEFERRED ITSELF, not from the published outcome: that would
            // depend on completion handlers running in registration order, which is not documented.
            // The session is read here rather than captured, because a start that claimed while this
            // teardown was joining is adopted inside it, after this point.
            teardown.invokeOnCompletion { cause ->
                @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                val released = cause == null && teardown.getCompleted() is TeardownResult.Released
                if (released) session?.let { voiceSessionGate.finishRelease(it) }
            }
        }
    }

    /**
     * Retry a HELD teardown against the CURRENT state (spec d885d207).
     *
     * The hold is not age-based: the same owner rechecks the unfinished jobs, and only verified
     * quiescence allows the remaining releases. Releases already recorded are skipped, and the
     * result stays Held until every release is confirmed — it is never silently reported as Released.
     */
    private fun retryHeldTeardown(
        previous: TeardownFailure,
        previousSource: Deferred<TeardownResult>,
    ): Deferred<TeardownResult> {
        Timber.i("[VoicePipeline] retrying held teardown (${previous.reason})")
        // SERIALIZED CREATION: two concurrent stops could each decide
        // to retry, start an attempt, and let the SLOWER one publish last, so an older attempt's
        // outcome overwrote a newer one and resurrected a hold that had already been resolved.
        // Creation and publication happen under one lock, and an attempt is only started while the
        // held teardown it was derived from is STILL the current one.
        return synchronized(retryLock) {
            if (stopInFlightJob !== previousSource) {
                // Someone else already replaced that teardown; their attempt is authoritative.
                return@synchronized (stopInFlightJob ?: previousSource)
            }
            val attempt = CoroutineScope(Dispatchers.IO).async {
                when (
                    val decision = TeardownRetry.decide(
                        recheck = { voiceAsrEngine.get().unfinishedProcessingJobs },
                        // The same production predicate the initial teardown uses (reviewer
                        // 3ecf1db0). Counting unfinished jobs alone treated a late processing
                        // FAILURE as quiescence, because the job had already dropped out of the live
                        // List. The retry now re-classifies what actually happened to each job the
                        // Hold covered, using `abnormalEngineFinish` and the engine's owned set,
                        // which deliberately outlives completion.
                        abnormalFinish = { job -> abnormalEngineFinish(job) },
                        heldJobs = { voiceAsrEngine.get().ownedJobs.toList() },
                        // A hold that is NOT about quiescence cannot be cured by an empty list
                        // : a failed stop or abnormal finish stays unproven.
                        // ONLY A QUIESCENCE HOLD MAY BE CLEARED BY OBSERVING QUIESCENCE (reviewer
                        // 97ab6e9a). `Residual` with no error is a work-outstanding hold that a
                        // recheck can legitimately resolve. `AmbiguousRelease` is NOT: the release
                        // may have taken effect before throwing, so replaying it could perform
                        // destructive cleanup twice, and no recheck can prove otherwise. It is
                        // therefore never exempt.
                        unresolvedHold = previous.verdict.takeIf {
                            when (it) {
                                is EngineQuiescence.Verdict.Residual -> it.error != null
                                is EngineQuiescence.Verdict.Settled -> false
                                else -> true
                            }
                        },
                    )
                ) {
                    is TeardownRetry.Decision.Quiescent -> {
                        // THE RETRY RELEASES ONLY WHILE THE SESSION IS STILL ITS OWN. A held teardown
                        // keeps the session, so this is normally true; if it is not, another session
                        // owns the shared objects and releasing them here would free resources that
                        // owner is using. Nothing is released in that case.
                        // THE TEARDOWN'S OWN SESSION, not the start's: an idle stop's claim lives here.
                        val session = teardownSession ?: voiceSession
                        if (session != null && !voiceSessionGate.holds(session)) {
                            Timber.w("[VoicePipeline] retry skipped: the voice session is no longer held")
                            return@async TeardownResult.Held(previous)
                        }
                        val all = ALL_RELEASES
                        val pending = TeardownRetry.pendingReleases(all, releasedResources)
                        val released = runCatching {
                            withContext(Dispatchers.Main) { releaseResources(pending, session) }
                        }
                        released.exceptionOrNull()?.let { error ->
                            Timber.e(error, "[VoicePipeline] retry release failed")
                            return@async TeardownResult.Held(
                                TeardownFailure(
                                    EngineQuiescence.Verdict.AmbiguousRelease(error),
                                ),
                            )
                        }
                        // NO BATCH ADD: releaseResources records each kind as it confirms, so
                        // re-adding would claim kinds whose release threw.
                        if (TeardownRetry.fullyReleased(all, releasedResources)) {
                            // Every release has now really happened, so the session may be given up.
                            // This is the only path that frees a session after a hold.
                            if (session != null) voiceSessionGate.finishRelease(session)
                            TeardownResult.Released
                        } else {
                            TeardownResult.Held(previous)
                        }
                    }

                    is TeardownRetry.Decision.StillHeld -> TeardownResult.Held(previous)

                    is TeardownRetry.Decision.Unproven -> TeardownResult.Held(previous)
                }
            }
            stopInFlightJob = attempt
            recordTeardownOutcome(attempt)
            attempt
        }
    }

    /**
     * The releases themselves, skipping anything already recorded as released.
     *
     * Splitting them out is what makes a retry safe: a repeated media-session or renderer release is
     * destructive, so only pending kinds may run (spec d885d207).
     */
    private fun releaseResources(pending: List<String>, session: VoiceSessionGate.Session?) {
        // RECORD EACH RELEASE AS IT CONFIRMS. Adding the whole batch after the
        // loop meant a throw halfway through lost the record of kinds that HAD already released, so a
        // retry would release them a second time — and a repeated media-session or renderer release
        // is destructive. Marking each one immediately makes the record match what really happened.
        //
        // A kind whose release throws is deliberately NOT recorded: it is not known to have
        // completed, so the ambiguity is preserved rather than assumed either way.
        // THE PROCESS-WIDE OBJECTS BELONG TO WHOEVER HOLDS THE SESSION. The recognizer and the
        // feedback renderer outlive any one service instance, so a teardown that does not own the
        // session must not free them: it would pull them out from under the instance that is using
        // them. Everything else here is this instance's own and is released regardless. Both release
        // passes come through this one function, so the rule holds for the retry as well.
        val ownsSharedResources = session != null && voiceSessionGate.holds(session)
        pending.forEach { kind ->
            if ((kind == "recognizer" || kind == "feedback") && !ownsSharedResources) {
                Timber.i("[VoicePipeline] keeping $kind: this stop does not own the voice session")
                return@forEach
            }
            when (kind) {
                "backend" -> {
                    wiredBackend?.release()
                    wiredBackend = null
                }

                "session" -> {
                    mediaSession?.isActive = false
                    mediaSession?.release()
                    mediaSession = null
                    // REMOVED WITH THE SESSION, both hooks: one left behind would report into a session that has
                    // ended, and the failure receiver is the same shape of leak.
                    voicePlaybackIntentExecutor.unbindDialogAbandonment()
                    voicePlaybackIntentExecutor.onRetirementFailure = null
                    gracePeriodSignal.onWindowEnded = null
                    gracePeriodSignal.onGracePeriodClosed = null
                }

                "recognizer" -> voiceRecognizer.release()

                "feedback" -> audioFeedbackRenderer.applyLifecycle(AudioFeedbackRenderer.Lifecycle.SessionEnded)

                "notification" -> notificationManager.cancelNotification()

                "foreground" -> stopForeground(STOP_FOREGROUND_REMOVE)
            }
            releasedResources.add(kind)
        }
    }

    /**
     * Observe a teardown result the platform path receives.
     *
     * The seam is the ONE stop authority, so its result must not be dropped here: a Held teardown
     * means the audio stack may still be owned, and that has to stay visible instead of the caller
     * assuming the stop succeeded.
     */
    // Judge an engine job's finish. The POLICY lives in EngineQuiescence so it is executable in a
    // control: a cancellation the engine initiated is expected shutdown, and a job that completed
    // without cancellation is clean.
    private fun abnormalEngineFinish(job: Job): Throwable? {
        val engine = voiceAsrEngine.get()
        // The recorded outcome and the expected-cancellation set are passed through (reviewer
        // 51baa020): without them the classification that distinguishes a real failure from our own
        // Shutdown never runs in production, however well the helper is controlled.
        return EngineQuiescence.abnormalEngineFinish(
            job,
            cancelledByEngine = engine.cancelledProcessingJobs,
            recordedCause = engine.recordedOutcome(job),
            expectedCancellation = engine.cancelledByThisTeardown,
        )
    }

    private fun observeTeardown(teardown: Deferred<TeardownResult>) {
        recordTeardownOutcome(teardown)
    }

    /**
     * THE ONE OWNER OF A TEARDOWN'S OUTCOME.
     *
     * There used to be two side-channel launches — one in the stop path, one at the platform seam —
     * each awaiting the same Deferred and then writing [teardownFailure]. They raced. A re-stop could
     * complete an existing Deferred while the field had not yet been updated, so a caller reading
     * `isCompleted` also read a stale `teardownFailure = null` and treated a HELD teardown as a
     * successful, non-retryable stop.
     *
     * The stop path does NOT read this field to decide a retry: it
     * consumes the completed Deferred's own result via [settleRecord], so an attempt's outcome is
     * always the one that attempt produced. This field exists for status and health surfaces, where a
     * slightly later publish is harmless. Claiming the two can never disagree would be false.
     */
    private fun recordTeardownOutcome(teardown: Deferred<TeardownResult>) {
        // THE ATTEMPT THIS CALLBACK BELONGS TO, captured now. Serializing
        // CREATION was not enough: the completion callbacks still published unconditionally, so an
        // older attempt finishing late could overwrite a newer attempt's outcome and reinstate a
        // hold that had already been resolved. Publication is guarded by the SAME ownership protocol
        // as creation, and an attempt may only publish while it is still the current one.
        val attempt = teardown
        teardown.invokeOnCompletion {
            // KEYED BY ATTEMPT, NOT BY "FIRST EVER". A compareAndSet(null, ...)
            // recorded the FIRST teardown forever, so a Held->Released retry could never replace it
            // and `teardownFailure` stayed stale: the retry would succeed and the service would go on
            // reporting a hold. Each attempt now owns its own record, and the CURRENT attempt is the
            // one the caller consults.
            synchronized(retryLock) {
                // A SUPERSEDED ATTEMPT PUBLISHES NOTHING. Its outcome was computed from a state the
                // newer attempt has already moved past, so publishing it would resurrect a stale
                // verdict. `stopInFlightJob` is the current attempt by construction.
                if (stopInFlightJob !== attempt) return@invokeOnCompletion
                teardownOutcome = settleRecord(attempt)
                teardownFailure = teardownOutcome?.failure
            }
        }
    }

    /** Classify what a completed teardown reports, without touching shared state. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun settleRecord(teardown: Deferred<TeardownResult>): TeardownOutcome {
        val outcome = runCatching { teardown.getCompleted() }
        val settled = outcome.getOrNull()
        return when (settled) {
            is TeardownResult.Released -> TeardownOutcome(Released = true)

            is TeardownResult.Held -> TeardownOutcome(Released = false, failure = settled.failure)

            null -> {
                val error = outcome.exceptionOrNull()
                    ?: IllegalStateException("teardown produced no result and no error")
                Timber.e(error, "[VoicePipeline] teardown itself failed")
                TeardownOutcome(
                    Released = false,
                    failure = TeardownFailure(EngineQuiescence.Verdict.AmbiguousRelease(error)),
                )
            }
        }
    }

    /** What a finished teardown reports, so completion and visibility are published together. */
    private class TeardownOutcome(val Released: Boolean, val failure: TeardownFailure? = null)

    private fun hasRequiredPermissions(): Boolean {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.FOREGROUND_SERVICE_MICROPHONE) ==
            PackageManager.PERMISSION_GRANTED
    }

    override fun onDestroy() {
        super.onDestroy()
        // SHUTDOWN IS THE DESTROY PATH: admission closes, what is queued is
        // processed in order with the stop last, and later posts fail at trySend — dropped,
        // no accounting.
        engineStart.shutdown()
        stopVoiceControl()
        // stopVoiceControl ended this session. The renderer and TTS engine remain owned by Hilt's
        // singleton component and will be reused by the next Service instance.
        // The controller keeps its own record of whether this service is running; without this it
        // would believe a service that the system killed is still alive and never start it again.
        voiceControlServiceController.onServiceStopped()
    }

    /** The blocked eligibility rules joined in the shared reason-log format (key=value;...). */
    private fun joinedBlockedReasons(rules: Map<String, VoiceControlRuleState>): String = rules
        .filter { it.value !is VoiceControlRuleState.Allowed }
        .entries
        .joinToString(";") { "${it.key}=${it.value}" }
}
