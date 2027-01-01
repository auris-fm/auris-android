@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics

import android.app.Notification
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.repositories.cloud.CloudTokenProviding
import au.com.shiftyjelly.pocketcasts.repositories.fingerprint.CloudConfig
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackend
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackendSelector
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.ModelSpec
import au.com.shiftyjelly.pocketcasts.voicecontrol.download.TestModelDownloadFixtures
import au.com.shiftyjelly.pocketcasts.voicecontrol.engine.CaptureAttachment
import au.com.shiftyjelly.pocketcasts.voicecontrol.engine.VoiceAsrEngine
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.ModelsReadyCondition
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.PlaybackContext
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent
import au.com.shiftyjelly.pocketcasts.voicecontrol.mode.ListeningModePolicy
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.CloudPlaybackContextState
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.CloudRouteSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.PlaybackContextMonitor
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.PlaybackContextProvider
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AndroidAudioRouteMonitor
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRoute
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.RouteAcquisition
import au.com.shiftyjelly.pocketcasts.voicecontrol.service.VoiceControlCaptureStateHolder
import au.com.shiftyjelly.pocketcasts.voicecontrol.service.VoiceControlService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoiceLifecycleWiringTest {

    private val engineStartedOnce = java.util.concurrent.atomic.AtomicInteger(0)
    private val readinessPending = java.util.concurrent.atomic.AtomicInteger(0)

    @Test
    fun `the injected cloud sink correlates its real hold and cancellation without request text`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            LifecycleLogCapture().use { log ->
                val signal = GracePeriodSignal()
                signal.onWakeWordDetected()
                val entered = CompletableDeferred<Unit>()
                var lookupMode = 0
                val config = mock<CloudConfig>()
                whenever(config.baseUrl()).thenReturn("https://example.invalid")
                val monitor = mock<PlaybackContextMonitor>()
                org.mockito.kotlin.whenever(monitor.userSeeks).thenReturn(kotlinx.coroutines.flow.emptyFlow())
                whenever(monitor.isHostAudioActive).thenReturn(MutableStateFlow(false))
                val sink = CloudRouteSink(
                    cloudConfig = config,
                    tokenProvider = object : CloudTokenProviding {
                        override suspend fun currentToken(): String? {
                            if (lookupMode == 1) throw kotlinx.coroutines.CancellationException("PRIVATE CANCELLATION")
                            if (lookupMode == 2) error("PRIVATE FAILURE")
                            entered.complete(Unit)
                            kotlinx.coroutines.awaitCancellation()
                        }
                    },
                    playbackSink = mock(), fingerprintTimingManager = mock(),
                    playbackContextProvider = object : PlaybackContextProvider {
                        override fun current() = PlaybackContext()
                    },
                    cloudPlaybackContextState = CloudPlaybackContextState(), analytics = mock(),
                    templateResolver = au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.SpokenTemplateResolver(emptyMap()),
                    currentLocale = { java.util.Locale.ENGLISH }, playbackContextMonitor = monitor,
                    audioPlayer = null, gracePeriodSignal = signal,
                )
                val prepared = sink.prepareTurn(
                    request = "PRIVATE UTTERANCE", context = PlaybackContext(),
                    isLiveGraceTurn = true, capturedOrigin = signal.currentGeneration, isWakeOriginated = true,
                    // A real utterance identity is a UUID: the diagnostic records a
                    // non-UUID as `request_id=invalid`, so a placeholder here would assert the
                    // opposite of the contract.
                    hint = null, logicalRequestId = "b7ce1a5e-1c1b-4a4f-9d1e-3f2c8a6d5e70", isRetry = false, sourceLanguage = "zh",
                )!!
                val turn = async { sink.dispatchPrepared(prepared) }
                entered.await()
                turn.cancelAndJoin()
                val lines = log.lines()
                val started = lines.first { it.contains("event=Turn reason=TurnStarted") }
                val owner = Regex("owner=(\\d+)").find(started)!!.groupValues[1]
                assertTrue(started.contains("request_id=${prepared.requestId}"))
                assertFalse(started.contains("request_id=-"))
                assertTrue(lines.any { it.contains("reason=HoldAcquired") && it.contains("owner=$owner ") })
                assertTrue(lines.any { it.contains("reason=TurnCancelled") && it.contains("owner=$owner ") })
                assertTrue(lines.any { it.contains("reason=HoldCancelled") && it.contains("owner=$owner ") })
                assertFalse(lines.any { it.contains("PRIVATE") || it.contains("example.invalid") })
                // Cancellation thrown by a child/provider occurs while the outer job is still active.
                lookupMode = 1
                val childCancelled = async { sink.dispatchPrepared(prepared, isRetry = true) }
                childCancelled.join()
                assertTrue(childCancelled.isCancelled)
                lookupMode = 2
                kotlinx.coroutines.supervisorScope {
                    val failed = async { sink.dispatchPrepared(prepared, isRetry = true) }
                    assertTrue(runCatching { failed.await() }.isFailure)
                }
                val all = log.lines()
                val owners = all.filter { it.contains("event=Turn reason=TurnStarted") }
                    .map { Regex("owner=(\\d+)").find(it)!!.groupValues[1] }
                assertTrue(all.any { it.contains("reason=TurnCancelled") && it.contains("owner=${owners[1]} ") })
                assertTrue(all.any { it.contains("reason=HoldCancelled") && it.contains("owner=${owners[1]} ") })
                assertTrue(all.any { it.contains("reason=TurnFailed") && it.contains("owner=${owners[2]} ") })
                assertFalse(all.any { it.contains("PRIVATE") })
                signal.onAppBackgrounded()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `real route callbacks retain their different sources`() = runTest {
        LifecycleLogCapture().use { log ->
            val context = ApplicationProvider.getApplicationContext<Context>()
            val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val signal = GracePeriodSignal()
            val monitor = AndroidAudioRouteMonitor(context, signal)
            signal.onWakeWordDetected()
            monitor.onDevicesChanged()
            signal.onWakeWordDetected()
            val headset = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BLE_HEADSET).build()
            shadowOf(manager).callOnCommunicationDeviceChangedListeners(headset)
            shadowOf(Looper.getMainLooper()).idle()
            signal.onWakeWordDetected()
            @Suppress("DEPRECATION")
            val intent = android.content.Intent(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
            context.sendBroadcast(intent)
            shadowOf(Looper.getMainLooper()).idle()
            signal.onWakeWordDetected()
            monitor.onExternalMicrophoneConfirmed()
            val lines = log.lines()
            for (source in listOf("Devices", "CommunicationDevice", "ScoState", "Acquisition")) {
                assertTrue(source, lines.any { it.contains("reason=RouteChanged source=$source ") })
            }
        }
    }

    /**
     * PRODUCTION ENTRY (onDestroy): onDestroy with a start still held in Starting —
     * the engine never attached. The owner's table stops the engine BEFORE onDestroy returns,
     * with no death accounting, and capture ends up off.
     */
    @Test
    fun `onDestroy with a start held in Starting stops the engine before it returns`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val scope = CoroutineScope(Dispatchers.Unconfined + kotlinx.coroutines.SupervisorJob())
        val service = VoiceControlService().also { it.voiceSessionGate = au.com.shiftyjelly.pocketcasts.voicecontrol.service.VoiceSessionGate() }
        try {
            val context = ApplicationProvider.getApplicationContext<Context>()
            android.content.ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
                .apply { isAccessible = true }.invoke(service, context)
            shadowOf(context as android.app.Application).grantPermissions(
                android.Manifest.permission.RECORD_AUDIO,
                android.Manifest.permission.FOREGROUND_SERVICE_MICROPHONE,
            )
            val signal = GracePeriodSignal()
            val ready = ModelsReadyCondition(isReady = true)
            val visibility = MutableStateFlow(true)
            val lifecycleProvider = object : au.com.shiftyjelly.pocketcasts.repositories.playback.AppLifecycleProvider {
                override val isInForeground = visibility
            }
            val foreground = au.com.shiftyjelly.pocketcasts.voicecontrol.foreground.ForegroundStateMonitor(lifecycleProvider, scope)
            val playbackState = MutableStateFlow(
                au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState(
                    state = au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState.State.PAUSED,
                    episodeUuid = "episode-id",
                ),
            )
            val playbackManager = mock<au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackManager>()
            whenever(playbackManager.playbackStateFlow).thenReturn(playbackState)
            whenever(playbackManager.userSeeks).thenReturn(kotlinx.coroutines.flow.MutableSharedFlow())
            val playbackMonitor = PlaybackContextMonitor(playbackManager, signal, backgroundScope)
            val settings = mock<au.com.shiftyjelly.pocketcasts.preferences.Settings>()
            val disabled = mock<au.com.shiftyjelly.pocketcasts.preferences.UserSetting<Boolean>>()
            whenever(disabled.flow).thenReturn(MutableStateFlow(false))
            whenever(settings.voiceControlUserDisabled).thenReturn(disabled)
            val setupStep = setupStepSetting("")
            val setupDone = setupDoneSetting(false)
            whenever(settings.onboardingSetupStep).thenReturn(setupStep)
            whenever(settings.onboardingSetupDone).thenReturn(setupDone)
            whenever(settings.hasCompletedOnboarding()).thenReturn(true)
            val setupAllowsListening = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.SetupAllowsListeningCondition(settings, scope = scope)
            val gate = au.com.shiftyjelly.pocketcasts.voicecontrol.di.VoiceControlModule.provideVoiceControlGate(
                playbackContextMonitor = playbackMonitor,
                settings = settings,
                deviceSupported = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.DeviceSupportedCondition(),
                modelsReady = ready,
                setupAllowsListening = setupAllowsListening,
                notOnCall = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotOnCallCondition(),
                notCasting = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotCastingCondition(),
                batteryOk = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.BatteryOkCondition(),
                appInForeground = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.AppInForegroundCondition(foreground, scope),
                otherAppPlaying = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.OtherAppPlayingCondition().apply { update(false) },
                notYieldingMic = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotYieldingMicCondition(au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.MicYieldRequest(), scope),
                scope = scope,
            )
            val route = MutableStateFlow<AudioRoute>(AudioRoute.Headset(true))
            val monitor = mock<AndroidAudioRouteMonitor>()
            whenever(monitor.route).thenReturn(route)
            whenever(monitor.availability).thenReturn(route)
            val engine = mock<VoiceAsrEngine>()
            val engineStopped = kotlinx.coroutines.CompletableDeferred<Unit>()
            whenever(engine.stop()).thenAnswer {
                engineStopped.complete(Unit)
                Unit
            }
            // The engine NEVER attaches: the start stays held in Starting.
            whenever(engine.start(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer {
                    engineStartedOnce.incrementAndGet()
                    CaptureAttachment(CompletableDeferred(true), kotlinx.coroutines.Job())
                }
            val backend = mock<AsrBackend>()
            whenever(backend.requiredModel).thenReturn(ModelSpec(files = emptyList(), targetDir = "test"))
            whenever(backend.ensureReady()).thenReturn(Result.success(Unit))
            val selector = mock<AsrBackendSelector>()
            whenever(selector.select()).thenReturn(backend)
            val acquisition = mock<RouteAcquisition>()
            whenever(acquisition.confirmCaptureStream()).thenReturn(true)
            whenever(acquisition.hasConfirmedStream).thenReturn(true)
            service.gate = gate
            service.notificationManager = mock {
                on { createDownloadingNotification() }.thenReturn(mock<Notification>())
                on { createListeningNotification(any()) }.thenReturn(mock<Notification>())
            }
            service.voiceRecognizer = mock()
            whenever(service.voiceRecognizer.ensureReady()).thenReturn(Result.success(Unit))
            service.voicePlaybackIntentExecutor = mock()
            service.voiceDialogManager = mock()
            service.playbackContextMonitor = playbackMonitor
            service.audioRouteMonitor = monitor
            service.listeningModePolicy = ListeningModePolicy(gate, monitor, signal, scope)
            service.voiceAsrEngine = dagger.Lazy { engine }
            service.asrBackendSelector = selector
            service.playbackBufferRecorder = mock()
            service.modelDownloadController = TestModelDownloadFixtures.readyController()
            service.modelManager = mock {
                on { isModelReady(any()) }.thenReturn(true)
                on { isModelReadyVerified(any()) }.thenReturn(true)
                on { isLfmModelReady() }.thenReturn(true)
                on { ensureModel(any()) }.thenReturn(Result.success(Unit))
                on { ensureLfmModel() }.thenReturn(Result.success(Unit))
            }
            service.setupAllowsListeningCondition = setupAllowsListening
            service.setupWakeWordRelay = au.com.shiftyjelly.pocketcasts.voicecontrol.setup.SetupWakeWordRelay()
            service.voiceControlServiceController = mock()
            service.audioFeedbackRenderer = mock()
            service.gracePeriodSignal = signal
            service.routeAcquisition = acquisition
            service.captureStateHolder = VoiceControlCaptureStateHolder()
            service.onStartCommand(null, 0, 1)
            fun pumpUntil(predicate: () -> Boolean) {
                repeat(500) {
                    runCurrent()
                    if (predicate()) return
                    Thread.sleep(10)
                }
                error("bounded service observer did not reach expected state")
            }
            pumpUntil { engineStartedOnce.get() > 0 }
            // The engine was asked to start but never attached: the owner is in Starting.
            assertFalse(service.captureStateHolder.capturing.value)

            // THE PRODUCTION ENTRY: destroy runs the owner's shutdown on Main; the engine is
            // stopped BEFORE onDestroy returns, with no death accounting.
            service.onDestroy()
            shadowOf(Looper.getMainLooper()).idle()
            runCurrent()
            assertTrue("the engine must be stopped before onDestroy returns", engineStopped.isCompleted)
            assertFalse(service.captureStateHolder.capturing.value)
            val engineStart = service.javaClass.getDeclaredField("engineStart").apply { isAccessible = true }
                .get(service) as au.com.shiftyjelly.pocketcasts.voicecontrol.service.EngineSessionLifecycle
            org.junit.Assert.assertFalse("no session survives destroy", engineStart.isStarted)
        } finally {
            Dispatchers.resetMain()
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    /**
     * PRODUCTION ENTRY (readiness): the gate closes during readiness while the
     * acquisition already holds a confirmed stream. The owner's refused-start path releases it:
     * the unowned stream must be closed by the owner, not stranded.
     */
    @Test
    fun `a gate closing during readiness releases the confirmed acquisition stream`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val scope = CoroutineScope(Dispatchers.Unconfined + kotlinx.coroutines.SupervisorJob())
        val service = VoiceControlService().also { it.voiceSessionGate = au.com.shiftyjelly.pocketcasts.voicecontrol.service.VoiceSessionGate() }
        try {
            val context = ApplicationProvider.getApplicationContext<Context>()
            android.content.ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
                .apply { isAccessible = true }.invoke(service, context)
            shadowOf(context as android.app.Application).grantPermissions(
                android.Manifest.permission.RECORD_AUDIO,
                android.Manifest.permission.FOREGROUND_SERVICE_MICROPHONE,
            )
            val signal = GracePeriodSignal()
            val ready = ModelsReadyCondition(isReady = true)
            val visibility = MutableStateFlow(true)
            val lifecycleProvider = object : au.com.shiftyjelly.pocketcasts.repositories.playback.AppLifecycleProvider {
                override val isInForeground = visibility
            }
            val foreground = au.com.shiftyjelly.pocketcasts.voicecontrol.foreground.ForegroundStateMonitor(lifecycleProvider, scope)
            val playbackState = MutableStateFlow(
                au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState(
                    state = au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState.State.PAUSED,
                    episodeUuid = "episode-id",
                ),
            )
            val playbackManager = mock<au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackManager>()
            whenever(playbackManager.playbackStateFlow).thenReturn(playbackState)
            whenever(playbackManager.userSeeks).thenReturn(kotlinx.coroutines.flow.MutableSharedFlow())
            val playbackMonitor = PlaybackContextMonitor(playbackManager, signal, backgroundScope)
            val settings = mock<au.com.shiftyjelly.pocketcasts.preferences.Settings>()
            val disabled = mock<au.com.shiftyjelly.pocketcasts.preferences.UserSetting<Boolean>>()
            whenever(disabled.flow).thenReturn(MutableStateFlow(false))
            whenever(settings.voiceControlUserDisabled).thenReturn(disabled)
            val setupStep = setupStepSetting("")
            val setupDone = setupDoneSetting(false)
            whenever(settings.onboardingSetupStep).thenReturn(setupStep)
            whenever(settings.onboardingSetupDone).thenReturn(setupDone)
            whenever(settings.hasCompletedOnboarding()).thenReturn(true)
            val otherApp = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.OtherAppPlayingCondition().apply { update(false) }
            val setupAllowsListening = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.SetupAllowsListeningCondition(settings, scope = scope)
            val gate = au.com.shiftyjelly.pocketcasts.voicecontrol.di.VoiceControlModule.provideVoiceControlGate(
                playbackContextMonitor = playbackMonitor,
                settings = settings,
                deviceSupported = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.DeviceSupportedCondition(),
                modelsReady = ready,
                setupAllowsListening = setupAllowsListening,
                notOnCall = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotOnCallCondition(),
                notCasting = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotCastingCondition(),
                batteryOk = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.BatteryOkCondition(),
                appInForeground = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.AppInForegroundCondition(foreground, scope),
                otherAppPlaying = otherApp,
                notYieldingMic = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotYieldingMicCondition(au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.MicYieldRequest(), scope),
                scope = scope,
            )
            val route = MutableStateFlow<AudioRoute>(AudioRoute.Headset(true))
            val monitor = mock<AndroidAudioRouteMonitor>()
            whenever(monitor.route).thenReturn(route)
            whenever(monitor.availability).thenReturn(route)
            val engine = mock<VoiceAsrEngine>()
            // Two readiness waits: the model readiness the start job suspends in before the gate's
            // observer is installed, and the engine-start readiness (runStartReadiness) the
            // observer later suspends in while the gate is still allowed.
            val readiness = CompletableDeferred<Unit>()
            val startReadiness = CompletableDeferred<Unit>()
            val readyCalls = java.util.concurrent.atomic.AtomicInteger(0)
            val backend = object : AsrBackend {
                override val requiredModel = ModelSpec(files = emptyList(), targetDir = "test")
                override suspend fun ensureReady(): Result<Unit> {
                    readinessPending.incrementAndGet()
                    if (readyCalls.getAndIncrement() == 0) readiness.await() else startReadiness.await()
                    return Result.success(Unit)
                }

                override suspend fun transcribe(samples: FloatArray, sampleRateHz: Int): au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrResult = error("unused")

                override val capabilities = au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrCapabilities(supportedLanguages = setOf("en"))

                override fun release() = Unit
            }
            val selector = mock<AsrBackendSelector>()
            whenever(selector.select()).thenReturn(backend)
            val acquisition = mock<RouteAcquisition>()
            whenever(acquisition.confirmCaptureStream()).thenReturn(true)
            whenever(acquisition.hasConfirmedStream).thenReturn(true)
            whenever(acquisition.release()).thenAnswer {
                RuntimeException("RELEASE-SOURCE").printStackTrace()
                Unit
            }
            service.gate = gate
            service.notificationManager = mock {
                on { createDownloadingNotification() }.thenReturn(mock<Notification>())
                on { createListeningNotification(any()) }.thenReturn(mock<Notification>())
            }
            service.voiceRecognizer = mock()
            whenever(service.voiceRecognizer.ensureReady()).thenReturn(Result.success(Unit))
            service.voicePlaybackIntentExecutor = mock()
            service.voiceDialogManager = mock()
            service.playbackContextMonitor = playbackMonitor
            service.audioRouteMonitor = monitor
            service.listeningModePolicy = ListeningModePolicy(gate, monitor, signal, scope)
            service.voiceAsrEngine = dagger.Lazy { engine }
            service.asrBackendSelector = selector
            service.playbackBufferRecorder = mock()
            service.modelDownloadController = TestModelDownloadFixtures.readyController()
            service.modelManager = mock {
                on { isModelReady(any()) }.thenReturn(true)
                on { isModelReadyVerified(any()) }.thenReturn(true)
                on { isLfmModelReady() }.thenReturn(true)
                on { ensureModel(any()) }.thenReturn(Result.success(Unit))
                on { ensureLfmModel() }.thenReturn(Result.success(Unit))
            }
            service.setupAllowsListeningCondition = setupAllowsListening
            service.setupWakeWordRelay = au.com.shiftyjelly.pocketcasts.voicecontrol.setup.SetupWakeWordRelay()
            service.voiceControlServiceController = mock()
            service.audioFeedbackRenderer = mock()
            service.gracePeriodSignal = signal
            service.routeAcquisition = acquisition
            service.captureStateHolder = VoiceControlCaptureStateHolder()
            service.onStartCommand(null, 0, 1)
            fun pumpUntil(predicate: () -> Boolean) {
                repeat(500) {
                    runCurrent()
                    if (predicate()) return
                    Thread.sleep(10)
                }
                error("bounded service observer did not reach expected state")
            }
            pumpUntil { readinessPending.get() > 0 }
            // The model readiness completes; the gate's observer installs, admits the start on the
            // still-allowed gate and suspends in the engine-start readiness.
            readiness.complete(Unit)
            shadowOf(Looper.getMainLooper()).idle()
            pumpUntil { readinessPending.get() >= 2 }
            // The caller is suspended in readiness. Now close the gate — and wait until the
            // gate's own recombination has actually observed it.
            otherApp.update(true)
            repeat(100) {
                runCurrent()
                shadowOf(Looper.getMainLooper()).idle()
                if (!gate.state.value.allowed) return@repeat
                Thread.sleep(10)
            }
            org.junit.Assert.assertFalse("the gate must be blocked before readiness completes", gate.state.value.allowed)
            startReadiness.complete(Unit)
            shadowOf(Looper.getMainLooper()).idle()
            runCurrent()
            // The owner refused the start (gate re-checked on Main) and released the unowned
            // confirmed stream itself; no engine start call, capture off.
            fun pumpUntil2(predicate: () -> Boolean) {
                repeat(500) {
                    runCurrent()
                    shadowOf(Looper.getMainLooper()).idle()
                    if (predicate()) return
                    Thread.sleep(10)
                }
                error("bounded wait for owner cleanup failed")
            }
            // The owner's refused-start path releases the unowned confirmed stream itself;
            // capture stays off. (A later gate change may legitimately trigger a fresh attempt;
            // this pins the refusal cleanup, not the admission decision.)
            pumpUntil2 { org.mockito.Mockito.mockingDetails(acquisition).invocations.any { it.method.name == "release" } }
            verify(acquisition, atLeastOnce()).release()
            assertFalse(service.captureStateHolder.capturing.value)
        } finally {
            Dispatchers.resetMain()
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    /**
     * PRODUCTION ENTRY (starting gap): the gate closes while the engine is STARTING —
     * started but its attachment never confirmed. The observer's eligibility stop must be
     * delivered through the owner's Starting row (engine stopped, route released, capture off,
     * no live-stop log), not wait for an attach callback that may never arrive.
     */
    @Test
    fun `a gate closing while the engine is starting stops it without an attach callback`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val scope = CoroutineScope(Dispatchers.Unconfined + kotlinx.coroutines.SupervisorJob())
        val service = VoiceControlService().also { it.voiceSessionGate = au.com.shiftyjelly.pocketcasts.voicecontrol.service.VoiceSessionGate() }
        try {
            val context = ApplicationProvider.getApplicationContext<Context>()
            android.content.ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
                .apply { isAccessible = true }.invoke(service, context)
            shadowOf(context as android.app.Application).grantPermissions(
                android.Manifest.permission.RECORD_AUDIO,
                android.Manifest.permission.FOREGROUND_SERVICE_MICROPHONE,
            )
            val signal = GracePeriodSignal()
            val ready = ModelsReadyCondition(isReady = true)
            val visibility = MutableStateFlow(true)
            val lifecycleProvider = object : au.com.shiftyjelly.pocketcasts.repositories.playback.AppLifecycleProvider {
                override val isInForeground = visibility
            }
            val foreground = au.com.shiftyjelly.pocketcasts.voicecontrol.foreground.ForegroundStateMonitor(lifecycleProvider, scope)
            val playbackState = MutableStateFlow(
                au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState(
                    state = au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState.State.PAUSED,
                    episodeUuid = "episode-id",
                ),
            )
            val playbackManager = mock<au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackManager>()
            whenever(playbackManager.playbackStateFlow).thenReturn(playbackState)
            whenever(playbackManager.userSeeks).thenReturn(kotlinx.coroutines.flow.MutableSharedFlow())
            val playbackMonitor = PlaybackContextMonitor(playbackManager, signal, backgroundScope)
            val settings = mock<au.com.shiftyjelly.pocketcasts.preferences.Settings>()
            val disabled = mock<au.com.shiftyjelly.pocketcasts.preferences.UserSetting<Boolean>>()
            whenever(disabled.flow).thenReturn(MutableStateFlow(false))
            whenever(settings.voiceControlUserDisabled).thenReturn(disabled)
            val setupStep = setupStepSetting("")
            val setupDone = setupDoneSetting(false)
            whenever(settings.onboardingSetupStep).thenReturn(setupStep)
            whenever(settings.onboardingSetupDone).thenReturn(setupDone)
            whenever(settings.hasCompletedOnboarding()).thenReturn(true)
            val otherApp = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.OtherAppPlayingCondition().apply { update(false) }
            val setupAllowsListening = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.SetupAllowsListeningCondition(settings, scope = scope)
            val gate = au.com.shiftyjelly.pocketcasts.voicecontrol.di.VoiceControlModule.provideVoiceControlGate(
                playbackContextMonitor = playbackMonitor,
                settings = settings,
                deviceSupported = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.DeviceSupportedCondition(),
                modelsReady = ready,
                setupAllowsListening = setupAllowsListening,
                notOnCall = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotOnCallCondition(),
                notCasting = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotCastingCondition(),
                batteryOk = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.BatteryOkCondition(),
                appInForeground = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.AppInForegroundCondition(foreground, scope),
                otherAppPlaying = otherApp,
                notYieldingMic = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotYieldingMicCondition(au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.MicYieldRequest(), scope),
                scope = scope,
            )
            val route = MutableStateFlow<AudioRoute>(AudioRoute.Headset(true))
            val monitor = mock<AndroidAudioRouteMonitor>()
            whenever(monitor.route).thenReturn(route)
            whenever(monitor.availability).thenReturn(route)
            val engine = mock<VoiceAsrEngine>()
            val engineStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
            val engineStopped = kotlinx.coroutines.CompletableDeferred<Unit>()
            // The start SUCCEEDS but the attachment never confirms (the caller suspends on
            // `CaptureAttachment.await()`): the owner stays Starting, and no onAttached callback
            // will ever arrive.
            whenever(engine.start(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer {
                    engineStarted.complete(Unit)
                    CaptureAttachment(CompletableDeferred(), kotlinx.coroutines.Job())
                }
            whenever(engine.stop()).thenAnswer {
                engineStopped.complete(Unit)
                Unit
            }
            val backend = mock<AsrBackend>()
            whenever(backend.requiredModel).thenReturn(ModelSpec(files = emptyList(), targetDir = "test"))
            whenever(backend.ensureReady()).thenReturn(Result.success(Unit))
            val selector = mock<AsrBackendSelector>()
            whenever(selector.select()).thenReturn(backend)
            val acquisition = mock<RouteAcquisition>()
            whenever(acquisition.confirmCaptureStream()).thenReturn(true)
            whenever(acquisition.hasConfirmedStream).thenReturn(true)
            service.gate = gate
            service.notificationManager = mock {
                on { createDownloadingNotification() }.thenReturn(mock<Notification>())
                on { createListeningNotification(any()) }.thenReturn(mock<Notification>())
            }
            service.voiceRecognizer = mock()
            whenever(service.voiceRecognizer.ensureReady()).thenReturn(Result.success(Unit))
            service.voicePlaybackIntentExecutor = mock()
            service.voiceDialogManager = mock()
            service.playbackContextMonitor = playbackMonitor
            service.audioRouteMonitor = monitor
            service.listeningModePolicy = ListeningModePolicy(gate, monitor, signal, scope)
            service.voiceAsrEngine = dagger.Lazy { engine }
            service.asrBackendSelector = selector
            service.playbackBufferRecorder = mock()
            service.modelDownloadController = TestModelDownloadFixtures.readyController()
            service.modelManager = mock {
                on { isModelReady(any()) }.thenReturn(true)
                on { isModelReadyVerified(any()) }.thenReturn(true)
                on { isLfmModelReady() }.thenReturn(true)
                on { ensureModel(any()) }.thenReturn(Result.success(Unit))
                on { ensureLfmModel() }.thenReturn(Result.success(Unit))
            }
            service.setupAllowsListeningCondition = setupAllowsListening
            service.setupWakeWordRelay = au.com.shiftyjelly.pocketcasts.voicecontrol.setup.SetupWakeWordRelay()
            service.voiceControlServiceController = mock()
            service.audioFeedbackRenderer = mock()
            service.gracePeriodSignal = signal
            service.routeAcquisition = acquisition
            service.captureStateHolder = VoiceControlCaptureStateHolder()
            timber.log.Timber.plant(object : timber.log.Timber.DebugTree() {
                override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                    if (message.contains("[VoicePipeline]")) println("TLOG: $message")
                }
            })
            service.onStartCommand(null, 0, 1)
            fun pumpUntil(predicate: () -> Boolean) {
                repeat(500) {
                    runCurrent()
                    shadowOf(Looper.getMainLooper()).idle()
                    if (predicate()) return
                    Thread.sleep(10)
                }
                error("bounded wait failed: started=${engineStarted.isCompleted} stopped=${engineStopped.isCompleted} capturing=${service.captureStateHolder.capturing.value}")
            }
            pumpUntil { engineStarted.isCompleted }
            // The engine was asked to start; the attachment is still pending: the owner is
            // Starting with no attach callback in flight.
            assertFalse(service.captureStateHolder.capturing.value)

            // THE GATE CLOSES while the engine is starting.
            otherApp.update(true)
            repeat(100) {
                testScheduler.advanceUntilIdle()
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(30)
                val mj = service.javaClass.getDeclaredField("modeJob").apply { isAccessible = true }.get(service) as kotlinx.coroutines.Job?
                if (it % 10 == 0) println("TDBG it=$it gate=" + gate.state.value.allowed + " mode=" + service.listeningModePolicy.mode.value + " modeJobActive=" + (mj?.isActive))
            }
            pumpUntil { engineStopped.isCompleted }
            // The owner's Starting row applied: engine stopped, capture off. (The stop happened
            // through the eligibility stop, not through an attach callback that never arrived.)
            assertFalse(service.captureStateHolder.capturing.value)
        } finally {
            Dispatchers.resetMain()
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun `the foreground monitor only publishes the transition and never closes grace`() = runTest {
        // the backgrounded close keys on the gate's own result, observed by the
        // service's Off observer (onCaptureDisallowed). The monitor is a publisher: closing grace
        // from a separate collector raced the gate's observation of the same flow. Its transition
        // is visible in the published foreground flow, and grace is untouched.
        LifecycleLogCapture().use { log ->
            val visibility = MutableStateFlow(true)
            val lifecycle = mock<au.com.shiftyjelly.pocketcasts.repositories.playback.AppLifecycleProvider>()
            whenever(lifecycle.isInForeground).thenReturn(visibility)
            val signal = GracePeriodSignal()
            val monitor = au.com.shiftyjelly.pocketcasts.voicecontrol.foreground.ForegroundStateMonitor(lifecycle, backgroundScope)
            runCurrent()
            signal.onWakeWordDetected()
            assertTrue("the wake opens a window", signal.isActive.value)
            visibility.value = false
            runCurrent()
            assertTrue("backgrounding must not close grace from the monitor", signal.isActive.value)
            assertFalse("the monitor still publishes the foreground state", monitor.isInForeground.value)
            assertTrue(
                "no grace event may carry the monitor's foreground source",
                log.lines().none { it.contains("source=Foreground") },
            )
        }
    }

    @Test
    fun `the actual service observer exports context loss and capture stop`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val scope = CoroutineScope(Dispatchers.Unconfined + kotlinx.coroutines.SupervisorJob())
        val service = VoiceControlService().also { it.voiceSessionGate = au.com.shiftyjelly.pocketcasts.voicecontrol.service.VoiceSessionGate() }
        // The actor must run on the test scheduler: a real IO lane processes Ended events behind
        // the test's back. Accounting is dispatched to the service scope exactly as production.
        var pendingCloud: kotlinx.coroutines.Job? = null
        try {
            LifecycleLogCapture().use { log ->
                val context = ApplicationProvider.getApplicationContext<Context>()
                android.content.ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
                    .apply { isAccessible = true }.invoke(service, context)
                shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.RECORD_AUDIO, android.Manifest.permission.FOREGROUND_SERVICE_MICROPHONE)
                val signal = GracePeriodSignal()
                val ready = ModelsReadyCondition(isReady = true)
                val visibility = MutableStateFlow(true)
                val lifecycle = object : au.com.shiftyjelly.pocketcasts.repositories.playback.AppLifecycleProvider {
                    override val isInForeground = visibility
                }
                val foreground = au.com.shiftyjelly.pocketcasts.voicecontrol.foreground.ForegroundStateMonitor(lifecycle, scope)
                val playbackState = MutableStateFlow(
                    au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState(
                        state = au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState.State.PAUSED,
                        episodeUuid = "episode-id",
                    ),
                )
                val playbackManager = mock<au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackManager>()
                whenever(playbackManager.playbackStateFlow).thenReturn(playbackState)
                whenever(playbackManager.userSeeks).thenReturn(kotlinx.coroutines.flow.MutableSharedFlow())
                val playbackMonitor = PlaybackContextMonitor(playbackManager, signal, backgroundScope)
                val settings = mock<au.com.shiftyjelly.pocketcasts.preferences.Settings>()
                val disabled = mock<au.com.shiftyjelly.pocketcasts.preferences.UserSetting<Boolean>>()
                whenever(disabled.flow).thenReturn(MutableStateFlow(false))
                whenever(settings.voiceControlUserDisabled).thenReturn(disabled)
                val setupStep = setupStepSetting("")
                val setupDone = setupDoneSetting(false)
                whenever(settings.onboardingSetupStep).thenReturn(setupStep)
                whenever(settings.onboardingSetupDone).thenReturn(setupDone)
                whenever(settings.hasCompletedOnboarding()).thenReturn(true)
                val otherApp = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.OtherAppPlayingCondition().apply { update(false) }
                val setupAllowsListening = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.SetupAllowsListeningCondition(settings, scope = scope)
                val gate = au.com.shiftyjelly.pocketcasts.voicecontrol.di.VoiceControlModule.provideVoiceControlGate(
                    playbackContextMonitor = playbackMonitor,
                    settings = settings,
                    deviceSupported = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.DeviceSupportedCondition(),
                    modelsReady = ready,
                    setupAllowsListening = setupAllowsListening,
                    notOnCall = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotOnCallCondition(),
                    notCasting = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotCastingCondition(),
                    batteryOk = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.BatteryOkCondition(),
                    appInForeground = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.AppInForegroundCondition(foreground, scope),
                    otherAppPlaying = otherApp,
                    notYieldingMic = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotYieldingMicCondition(au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.MicYieldRequest(), scope),
                    scope = scope,
                )
                val requestContext = object : PlaybackContextProvider {
                    override fun current() = PlaybackContext(episodeId = playbackState.value.episodeUuid.takeIf { it.isNotBlank() })
                }
                val entered = CompletableDeferred<Unit>()
                val finish = CompletableDeferred<Unit>()
                val config = mock<CloudConfig>()
                whenever(config.baseUrl()).thenReturn("https://example.invalid")
                val cloudSink = CloudRouteSink(
                    cloudConfig = config,
                    tokenProvider = object : CloudTokenProviding {
                        override suspend fun currentToken(): String? {
                            entered.complete(Unit)
                            finish.await()
                            return null
                        }
                    },
                    playbackSink = mock(), fingerprintTimingManager = mock(), playbackContextProvider = requestContext,
                    cloudPlaybackContextState = CloudPlaybackContextState(), analytics = mock(),
                    templateResolver = au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.SpokenTemplateResolver(emptyMap()),
                    currentLocale = { java.util.Locale.ENGLISH }, playbackContextMonitor = playbackMonitor,
                    audioPlayer = null, gracePeriodSignal = signal,
                )
                val executor = au.com.shiftyjelly.pocketcasts.voicecontrol.playback.VoicePlaybackIntentExecutor(
                    playbackSink = mock(), effectsSink = mock(), volumeSink = mock(), sleepSink = mock(),
                    chapterSink = mock(), bookmarkSink = mock(), cloudRouteSink = cloudSink,
                    playbackContextProvider = requestContext, queueSink = mock(), playbackQuerySink = mock(),
                    statsQuerySink = mock(), gracePeriodSignal = signal, playbackManager = playbackManager,
                    playbackContextMonitor = playbackMonitor,
                )
                val route = MutableStateFlow<AudioRoute>(AudioRoute.Headset(true))
                val monitor = mock<AndroidAudioRouteMonitor>()
                var reopenBeforeQueuedOff = false
                whenever(monitor.route).thenAnswer {
                    if (reopenBeforeQueuedOff) {
                        reopenBeforeQueuedOff = false
                        // Eligibility recovers after Off was emitted but before its observer handles it.
                        visibility.value = true
                        signal.onWakeWordDetected()
                    }
                    route
                }
                whenever(monitor.availability).thenReturn(route)
                val engine = mock<VoiceAsrEngine>()
                var terminate: () -> Unit = {}
                whenever(engine.start(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                    .thenAnswer { invocation ->
                        terminate = invocation.getArgument(8)
                        // THE NATIVE ATTACH PATH POSTS INTO THE OWNER: the fake engine invokes
                        // onAttached before the attachment completes, exactly as production.
                        invocation.getArgument<() -> Unit>(9)()
                        CaptureAttachment(CompletableDeferred(true), kotlinx.coroutines.Job())
                    }
                val backend = mock<AsrBackend>()
                whenever(backend.requiredModel).thenReturn(ModelSpec(files = emptyList(), targetDir = "test"))
                whenever(backend.ensureReady()).thenReturn(Result.success(Unit))
                val selector = mock<AsrBackendSelector>()
                whenever(selector.select()).thenReturn(backend)
                val acquisition = mock<RouteAcquisition>()
                whenever(acquisition.confirmCaptureStream()).thenReturn(true)
                service.gate = gate
                service.notificationManager = mock {
                    on { createDownloadingNotification() }.thenReturn(mock<Notification>())
                    on { createListeningNotification(any()) }.thenReturn(mock<Notification>())
                }
                service.voiceRecognizer = mock()
                whenever(service.voiceRecognizer.ensureReady()).thenReturn(Result.success(Unit))
                service.voicePlaybackIntentExecutor = executor
                service.voiceDialogManager = mock()
                service.playbackContextMonitor = playbackMonitor
                service.audioRouteMonitor = monitor
                service.listeningModePolicy = ListeningModePolicy(gate, monitor, signal, scope)
                service.voiceAsrEngine = dagger.Lazy { engine }
                service.asrBackendSelector = selector
                service.playbackBufferRecorder = mock()
                // EnsureModelsReady reads digest-VERIFIED readiness; an unstubbed verified
                // Check returns a null Boolean and the unboxing npe kills the io start job, so
                // The observer never installs and capture never starts.
                service.modelDownloadController = TestModelDownloadFixtures.readyController()
                service.modelManager = mock {
                    on { isModelReady(any()) }.thenReturn(true)
                    on { isModelReadyVerified(any()) }.thenReturn(true)
                    on { isLfmModelReady() }.thenReturn(true)
                    on { ensureModel(any()) }.thenReturn(Result.success(Unit))
                    on { ensureLfmModel() }.thenReturn(Result.success(Unit))
                }
                service.setupAllowsListeningCondition = setupAllowsListening
                service.setupWakeWordRelay = au.com.shiftyjelly.pocketcasts.voicecontrol.setup.SetupWakeWordRelay()
                service.voiceControlServiceController = mock()
                service.audioFeedbackRenderer = mock()
                service.gracePeriodSignal = signal
                service.routeAcquisition = acquisition
                service.captureStateHolder = VoiceControlCaptureStateHolder()
                service.onStartCommand(null, 0, 1)
                fun pumpUntil(predicate: () -> Boolean) {
                    repeat(500) {
                        runCurrent()
                        if (predicate()) return
                        Thread.sleep(10)
                    }
                    error("bounded service observer did not reach expected capture state")
                }
                pumpUntil { service.captureStateHolder.capturing.value }
                signal.onWakeWordDetected()
                runCurrent()
                assertTrue("a fresh wake cannot be canceled by a stale derived Off", signal.isActive.value)
                terminate()
                runCurrent()
                pumpUntil { service.captureStateHolder.capturing.value }
                val origin = signal.currentGeneration
                val prepared = cloudSink.prepareTurn(
                    "controlled question",
                    requestContext.current(),
                    capturedOrigin = origin,
                    logicalRequestId = "held-question",
                )!!
                val cloudReply = async { cloudSink.dispatchPrepared(prepared) }
                pendingCloud = cloudReply
                entered.await()
                visibility.value = false
                runCurrent()
                assertTrue("background with a paused playable episode remains eligible", gate.state.value.allowed)
                assertTrue(service.captureStateHolder.capturing.value)
                assertTrue(signal.isCurrent(origin))
                org.junit.Assert.assertSame(prepared, cloudSink.retainedTurnFor("held-question"))
                playbackState.value = au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState()
                runCurrent()
                assertFalse("grace must not substitute for the last real listening context", gate.state.value.contextPassed)
                pumpUntil { !service.captureStateHolder.capturing.value }
                assertFalse(signal.isActive.value)
                assertTrue(signal.isClosedByPrivacy())
                org.junit.Assert.assertNull("the actual service binding retires invalidated work", cloudSink.retainedTurnFor("held-question"))
                finish.complete(Unit)
                cloudReply.await()
                signal.onCommandRecognized(fromGeneration = origin)
                assertFalse("late cloud completion cannot restore context-invalidated grace", signal.isActive.value)
                visibility.value = true
                pumpUntil { service.captureStateHolder.capturing.value }
                assertFalse("context recovery alone does not reopen grace", signal.isActive.value)
                signal.onWakeWordDetected()
                runCurrent()
                assertTrue("a fresh eligible wake survives derived mode updates", signal.isActive.value)
                val blockedHold = signal.holdCloudTurn()!!
                ready.update(isReady = false)
                pumpUntil { !service.captureStateHolder.capturing.value }
                assertFalse("a capture blocker invalidates even a live cloud hold", signal.isActive.value)
                assertTrue(signal.isClosedByPrivacy())
                signal.finishCloudTurn(blockedHold)
                ready.update(isReady = true)
                runCurrent()
                assertFalse("clearing the blocker and late completion cannot reopen grace", signal.isActive.value)
                signal.onWakeWordDetected()
                pumpUntil { service.captureStateHolder.capturing.value }
                visibility.value = false
                pumpUntil { !service.captureStateHolder.capturing.value }
                verify(engine, org.mockito.kotlin.times(3)).stop()
                visibility.value = true
                pumpUntil { service.captureStateHolder.capturing.value }
                signal.onWakeWordDetected()
                val oldHold = signal.holdCloudTurn()!!
                reopenBeforeQueuedOff = true
                visibility.value = false
                pumpUntil { !reopenBeforeQueuedOff && service.captureStateHolder.capturing.value }
                assertTrue("an observed stale Off cannot invalidate the new eligible wake", signal.isActive.value)
                assertTrue(gate.state.value.allowed)
                signal.finishCloudTurn(oldHold)
                assertTrue(signal.isActive.value)
                assertTrue("the service actually observed Off after eligibility recovered", log.lines().any { it.contains("event=Eligibility") && it.contains("mode=Off") && it.contains("gate=15 ") })
                service.onDestroy()
                val lines = log.lines()
                assertTrue(lines.any { it.contains("event=Capture reason=PipelineTerminated source=CapturePipeline") })
                assertTrue(lines.any { it.contains("event=Capture reason=ServiceStopped source=ServiceStop") })
                assertTrue(lines.any { it.contains("event=Capture reason=CaptureStarted") && it.contains("prior_capture=false capture=true") })
                assertTrue(lines.any { it.contains("event=Eligibility") && it.contains("mode=Off") })
                assertTrue(lines.any { it.contains("event=Gate") && it.contains("gate=3 ") && it.contains("changed_rules=256") })
                assertTrue(lines.any { it.contains("event=Capture reason=EligibilityOff source=ServiceObserver") && it.contains("prior_capture=true capture=false") })
            }
        } finally {
            pendingCloud?.cancelAndJoin()
            runCatching { service.onDestroy() }
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            Dispatchers.resetMain()
        }
    }

    /**
     * The `NotOnCall` gate now reads call state from `AudioManager`'s audio mode. At the service
     * level: a call starting must block the gate and stop an active capture with the spec-required
     * `mic_capture_stopped` event carrying the `on_call` reason; a call ending must allow capture
     * again.
     */
    @Test
    fun `a call starting stops capture with mic_capture_stopped (reason on_call) and a call ending allows capture again`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val scope = CoroutineScope(Dispatchers.Unconfined + kotlinx.coroutines.SupervisorJob())
        val service = VoiceControlService().also { it.voiceSessionGate = au.com.shiftyjelly.pocketcasts.voicecontrol.service.VoiceSessionGate() }
        // The actor must run on the test scheduler: a real IO lane processes Ended events behind
        // the test's back. Accounting is dispatched to the service scope exactly as production.
        try {
            LifecycleLogCapture().use { log ->
                val context = ApplicationProvider.getApplicationContext<Context>()
                android.content.ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
                    .apply { isAccessible = true }.invoke(service, context)
                shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.RECORD_AUDIO, android.Manifest.permission.FOREGROUND_SERVICE_MICROPHONE)
                val signal = GracePeriodSignal()
                val ready = ModelsReadyCondition(isReady = true)
                val visibility = MutableStateFlow(true)
                val lifecycle = object : au.com.shiftyjelly.pocketcasts.repositories.playback.AppLifecycleProvider {
                    override val isInForeground = visibility
                }
                val foreground = au.com.shiftyjelly.pocketcasts.voicecontrol.foreground.ForegroundStateMonitor(lifecycle, scope)
                val playbackState = MutableStateFlow(
                    au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState(
                        state = au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState.State.PAUSED,
                        episodeUuid = "episode-id",
                    ),
                )
                val playbackManager = mock<au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackManager>()
                whenever(playbackManager.playbackStateFlow).thenReturn(playbackState)
                whenever(playbackManager.userSeeks).thenReturn(kotlinx.coroutines.flow.MutableSharedFlow())
                val playbackMonitor = PlaybackContextMonitor(playbackManager, signal, backgroundScope)
                val settings = mock<au.com.shiftyjelly.pocketcasts.preferences.Settings>()
                val disabled = mock<au.com.shiftyjelly.pocketcasts.preferences.UserSetting<Boolean>>()
                whenever(disabled.flow).thenReturn(MutableStateFlow(false))
                whenever(settings.voiceControlUserDisabled).thenReturn(disabled)
                val setupStep = setupStepSetting("")
                val setupDone = setupDoneSetting(false)
                whenever(settings.onboardingSetupStep).thenReturn(setupStep)
                whenever(settings.onboardingSetupDone).thenReturn(setupDone)
                whenever(settings.hasCompletedOnboarding()).thenReturn(true)
                val notOnCall = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotOnCallCondition()
                val setupAllowsListening = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.SetupAllowsListeningCondition(settings, scope = scope)
                val gate = au.com.shiftyjelly.pocketcasts.voicecontrol.di.VoiceControlModule.provideVoiceControlGate(
                    playbackContextMonitor = playbackMonitor,
                    settings = settings,
                    deviceSupported = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.DeviceSupportedCondition(),
                    modelsReady = ready,
                    setupAllowsListening = setupAllowsListening,
                    notOnCall = notOnCall,
                    notCasting = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotCastingCondition(),
                    batteryOk = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.BatteryOkCondition(),
                    appInForeground = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.AppInForegroundCondition(foreground, scope),
                    otherAppPlaying = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.OtherAppPlayingCondition().apply { update(false) },
                    notYieldingMic = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotYieldingMicCondition(au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.MicYieldRequest(), scope),
                    scope = scope,
                )
                val route = MutableStateFlow<AudioRoute>(AudioRoute.Headset(true))
                val monitor = mock<AndroidAudioRouteMonitor>()
                whenever(monitor.route).thenReturn(route)
                whenever(monitor.availability).thenReturn(route)
                val engine = mock<VoiceAsrEngine>()
                whenever(engine.start(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                    .thenAnswer { invocation ->
                        // The native attach path posts into the owner before completing, as production.
                        invocation.getArgument<() -> Unit>(9)()
                        CaptureAttachment(CompletableDeferred(true), kotlinx.coroutines.Job())
                    }
                val backend = mock<AsrBackend>()
                whenever(backend.requiredModel).thenReturn(ModelSpec(files = emptyList(), targetDir = "test"))
                whenever(backend.ensureReady()).thenReturn(Result.success(Unit))
                val selector = mock<AsrBackendSelector>()
                whenever(selector.select()).thenReturn(backend)
                val acquisition = mock<RouteAcquisition>()
                whenever(acquisition.confirmCaptureStream()).thenReturn(true)
                service.gate = gate
                service.notificationManager = mock {
                    on { createDownloadingNotification() }.thenReturn(mock<Notification>())
                    on { createListeningNotification(any()) }.thenReturn(mock<Notification>())
                }
                service.voiceRecognizer = mock()
                whenever(service.voiceRecognizer.ensureReady()).thenReturn(Result.success(Unit))
                service.voicePlaybackIntentExecutor = mock()
                service.voiceDialogManager = mock()
                service.playbackContextMonitor = playbackMonitor
                service.audioRouteMonitor = monitor
                service.listeningModePolicy = ListeningModePolicy(gate, monitor, signal, scope)
                service.voiceAsrEngine = dagger.Lazy { engine }
                service.asrBackendSelector = selector
                service.playbackBufferRecorder = mock()
                service.modelDownloadController = TestModelDownloadFixtures.readyController()
                service.modelManager = mock {
                    on { isModelReady(any()) }.thenReturn(true)
                    on { isModelReadyVerified(any()) }.thenReturn(true)
                    on { isLfmModelReady() }.thenReturn(true)
                    on { ensureModel(any()) }.thenReturn(Result.success(Unit))
                    on { ensureLfmModel() }.thenReturn(Result.success(Unit))
                }
                service.setupAllowsListeningCondition = setupAllowsListening
                service.setupWakeWordRelay = au.com.shiftyjelly.pocketcasts.voicecontrol.setup.SetupWakeWordRelay()
                service.voiceControlServiceController = mock()
                service.audioFeedbackRenderer = mock()
                service.gracePeriodSignal = signal
                service.routeAcquisition = acquisition
                service.captureStateHolder = VoiceControlCaptureStateHolder()
                service.onStartCommand(null, 0, 1)
                fun pumpUntil(predicate: () -> Boolean) {
                    repeat(500) {
                        runCurrent()
                        if (predicate()) return
                        Thread.sleep(10)
                    }
                    error("bounded service observer did not reach expected capture state")
                }
                pumpUntil { service.captureStateHolder.capturing.value }
                assertTrue("capture starts with no call", gate.state.value.allowed)

                notOnCall.updateInCall(true)
                pumpUntil { !service.captureStateHolder.capturing.value }
                val rule = gate.state.value.rules[au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotOnCallCondition.ID]
                val blocked = rule as? au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlRuleState.Blocked
                assertTrue("the call blocks the NotOnCall rule with the on_call reason", blocked?.reason == "on_call")
                assertTrue("the capture stop is the service's eligibility-off stop of a live capture", log.lines().any { it.contains("event=Capture reason=EligibilityOff source=ServiceObserver") && it.contains("prior_capture=true capture=false") })

                notOnCall.updateInCall(false)
                pumpUntil { service.captureStateHolder.capturing.value }
                assertTrue("a call ending allows capture again", gate.state.value.allowed)
            }
        } finally {
            runCatching { service.onDestroy() }
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            Dispatchers.resetMain()
        }
    }

    /**
     * Help & feedback taking the mic for the keyboard is the user's own doing: the yield stop
     * logs `mic_capture_stopped: reasons=NotYieldingMic` at INFO (`I ` prefix) and marks no
     * `CaptureResumption`, since the user asked for the stop; closing the request allows capture
     * again.
     */
    @Test
    fun `help and feedback taking the mic stops capture at INFO without marking a resumption`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val scope = CoroutineScope(Dispatchers.Unconfined + kotlinx.coroutines.SupervisorJob())
        val service = VoiceControlService().also { it.voiceSessionGate = au.com.shiftyjelly.pocketcasts.voicecontrol.service.VoiceSessionGate() }
        // The actor must run on the test scheduler: a real IO lane processes Ended events behind
        // the test's back. Accounting is dispatched to the service scope exactly as production.
        val stopLines = java.util.concurrent.CopyOnWriteArrayList<String>()
        val stopTree = object : timber.log.Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                if (message.contains("mic_capture_stopped")) stopLines.add((if (priority == android.util.Log.INFO) "I " else "X ") + message)
            }
        }
        timber.log.Timber.plant(stopTree)
        try {
            LifecycleLogCapture().use { log ->
                val context = ApplicationProvider.getApplicationContext<Context>()
                android.content.ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
                    .apply { isAccessible = true }.invoke(service, context)
                shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.RECORD_AUDIO, android.Manifest.permission.FOREGROUND_SERVICE_MICROPHONE)
                val signal = GracePeriodSignal()
                val ready = ModelsReadyCondition(isReady = true)
                val visibility = MutableStateFlow(true)
                val lifecycle = object : au.com.shiftyjelly.pocketcasts.repositories.playback.AppLifecycleProvider {
                    override val isInForeground = visibility
                }
                val foreground = au.com.shiftyjelly.pocketcasts.voicecontrol.foreground.ForegroundStateMonitor(lifecycle, scope)
                val playbackState = MutableStateFlow(
                    au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState(
                        state = au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackState.State.PAUSED,
                        episodeUuid = "episode-id",
                    ),
                )
                val playbackManager = mock<au.com.shiftyjelly.pocketcasts.repositories.playback.PlaybackManager>()
                whenever(playbackManager.playbackStateFlow).thenReturn(playbackState)
                whenever(playbackManager.userSeeks).thenReturn(kotlinx.coroutines.flow.MutableSharedFlow())
                val playbackMonitor = PlaybackContextMonitor(playbackManager, signal, backgroundScope)
                val settings = mock<au.com.shiftyjelly.pocketcasts.preferences.Settings>()
                val disabled = mock<au.com.shiftyjelly.pocketcasts.preferences.UserSetting<Boolean>>()
                whenever(disabled.flow).thenReturn(MutableStateFlow(false))
                whenever(settings.voiceControlUserDisabled).thenReturn(disabled)
                val setupStep = setupStepSetting("")
                val setupDone = setupDoneSetting(false)
                whenever(settings.onboardingSetupStep).thenReturn(setupStep)
                whenever(settings.onboardingSetupDone).thenReturn(setupDone)
                whenever(settings.hasCompletedOnboarding()).thenReturn(true)
                val notOnCall = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotOnCallCondition()
                val yieldRequest = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.MicYieldRequest()
                val setupAllowsListening = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.SetupAllowsListeningCondition(settings, scope = scope)
                val gate = au.com.shiftyjelly.pocketcasts.voicecontrol.di.VoiceControlModule.provideVoiceControlGate(
                    playbackContextMonitor = playbackMonitor,
                    settings = settings,
                    deviceSupported = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.DeviceSupportedCondition(),
                    modelsReady = ready,
                    setupAllowsListening = setupAllowsListening,
                    notOnCall = notOnCall,
                    notCasting = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotCastingCondition(),
                    batteryOk = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.BatteryOkCondition(),
                    appInForeground = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.AppInForegroundCondition(foreground, scope),
                    otherAppPlaying = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.OtherAppPlayingCondition().apply { update(false) },
                    notYieldingMic = au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotYieldingMicCondition(yieldRequest, scope),
                    scope = scope,
                )
                val route = MutableStateFlow<AudioRoute>(AudioRoute.Headset(true))
                val monitor = mock<AndroidAudioRouteMonitor>()
                whenever(monitor.route).thenReturn(route)
                whenever(monitor.availability).thenReturn(route)
                val engine = mock<VoiceAsrEngine>()
                whenever(engine.start(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                    .thenAnswer { invocation ->
                        // The native attach path posts into the owner before completing, as production.
                        invocation.getArgument<() -> Unit>(9)()
                        CaptureAttachment(CompletableDeferred(true), kotlinx.coroutines.Job())
                    }
                val backend = mock<AsrBackend>()
                whenever(backend.requiredModel).thenReturn(ModelSpec(files = emptyList(), targetDir = "test"))
                whenever(backend.ensureReady()).thenReturn(Result.success(Unit))
                val selector = mock<AsrBackendSelector>()
                whenever(selector.select()).thenReturn(backend)
                val acquisition = mock<RouteAcquisition>()
                whenever(acquisition.confirmCaptureStream()).thenReturn(true)
                service.gate = gate
                service.notificationManager = mock {
                    on { createDownloadingNotification() }.thenReturn(mock<Notification>())
                    on { createListeningNotification(any()) }.thenReturn(mock<Notification>())
                }
                service.voiceRecognizer = mock()
                whenever(service.voiceRecognizer.ensureReady()).thenReturn(Result.success(Unit))
                service.voicePlaybackIntentExecutor = mock()
                service.voiceDialogManager = mock()
                service.playbackContextMonitor = playbackMonitor
                service.audioRouteMonitor = monitor
                service.listeningModePolicy = ListeningModePolicy(gate, monitor, signal, scope)
                service.voiceAsrEngine = dagger.Lazy { engine }
                service.asrBackendSelector = selector
                service.playbackBufferRecorder = mock()
                service.modelDownloadController = TestModelDownloadFixtures.readyController()
                service.modelManager = mock {
                    on { isModelReady(any()) }.thenReturn(true)
                    on { isModelReadyVerified(any()) }.thenReturn(true)
                    on { isLfmModelReady() }.thenReturn(true)
                    on { ensureModel(any()) }.thenReturn(Result.success(Unit))
                    on { ensureLfmModel() }.thenReturn(Result.success(Unit))
                }
                service.setupAllowsListeningCondition = setupAllowsListening
                service.setupWakeWordRelay = au.com.shiftyjelly.pocketcasts.voicecontrol.setup.SetupWakeWordRelay()
                service.voiceControlServiceController = mock()
                val audioFeedbackRenderer = mock<au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.AudioFeedbackRenderer>()
                service.audioFeedbackRenderer = audioFeedbackRenderer
                service.gracePeriodSignal = signal
                service.routeAcquisition = acquisition
                service.captureStateHolder = VoiceControlCaptureStateHolder()
                service.onStartCommand(null, 0, 1)
                fun pumpUntil(predicate: () -> Boolean) {
                    repeat(500) {
                        runCurrent()
                        if (predicate()) return
                        Thread.sleep(10)
                    }
                    error("bounded service observer did not reach expected capture state")
                }
                pumpUntil { service.captureStateHolder.capturing.value }
                assertTrue("capture starts with the yield request closed", gate.state.value.allowed)

                yieldRequest.setOpen(true)
                pumpUntil { !service.captureStateHolder.capturing.value }
                val rule = gate.state.value.rules[au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotYieldingMicCondition.ID]
                val blocked = rule as? au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlRuleState.Blocked
                assertTrue("the request blocks the NotYieldingMic rule with its reason", blocked?.reason == "NotYieldingMic")
                val stopped = stopLines.singleOrNull { it.contains("mic_yield=Blocked(reason=NotYieldingMic)") }
                assertTrue("the stop logs mic_capture_stopped for the yield reason; saw: $stopLines", stopped != null)
                assertTrue("the yield stop is the user's own, so it logs at INFO: $stopped", stopped!!.startsWith("I "))
                yieldRequest.setOpen(false)
                pumpUntil { service.captureStateHolder.capturing.value }
                assertTrue("closing the request allows capture again", gate.state.value.allowed)
            }
        } finally {
            runCatching { service.onDestroy() }
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            timber.log.Timber.uproot(stopTree)
            Dispatchers.resetMain()
        }
    }

    private fun setupStepSetting(value: String): au.com.shiftyjelly.pocketcasts.preferences.UserSetting<String> {
        val setting = mock<au.com.shiftyjelly.pocketcasts.preferences.UserSetting<String>>()
        whenever(setting.flow).thenReturn(MutableStateFlow(value))
        return setting
    }

    private fun setupDoneSetting(value: Boolean): au.com.shiftyjelly.pocketcasts.preferences.UserSetting<Boolean> {
        val setting = mock<au.com.shiftyjelly.pocketcasts.preferences.UserSetting<Boolean>>()
        whenever(setting.flow).thenReturn(MutableStateFlow(value))
        return setting
    }
}
