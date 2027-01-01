package au.com.shiftyjelly.pocketcasts.voicecontrol.di

import android.content.Context
import android.media.AudioManager
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import au.com.shiftyjelly.pocketcasts.coroutines.di.ApplicationScope
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.GoogleMlKitTranslator
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.TranslationStage
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CaptureHardware
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.MicrophoneCapture
import au.com.shiftyjelly.pocketcasts.voicecontrol.audio.OboeCaptureHardware
import au.com.shiftyjelly.pocketcasts.voicecontrol.dialog.PendingConfirmationStore
import au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder
import au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.AudioFeedbackRenderer
import au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.EarconPlayer
import au.com.shiftyjelly.pocketcasts.voicecontrol.foreground.ForegroundStateMonitor
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.AudioModeCallWatcher
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.EnabledByUserCondition
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.SignInRequestSignal
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlGate
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlRule
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.AppInForegroundCondition
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.BatteryOkCondition
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.DeviceSupportedCondition
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.MicYieldRequest
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.ModelsReadyCondition
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotCastingCondition
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotOnCallCondition
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.NotYieldingMicCondition
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.OtherAppPlayingCondition
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.SetupAllowsListeningCondition
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.SetupModelsReadyRule
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceResponse
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.lfm.LfmIntentRouter
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelManager
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.VoiceRecognizer
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.AudioManagerVolumeSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.CloudPlaybackContextState
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.CloudRouteAnalytics
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.CloudRouteSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.PlaybackContextActiveCondition
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.PlaybackContextMonitor
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.PlaybackContextProvider
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.PlaybackManagerBookmarkSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.PlaybackManagerChapterSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.PlaybackManagerEffectsSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.PlaybackManagerPlaybackContextProvider
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.PlaybackManagerPlaybackSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.PlaybackQuerySink
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.SleepTimerSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.StatsQuerySink
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.TimberCloudRouteAnalytics
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.UpNextQueueSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.VoiceBookmarkSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.VoiceChapterSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.VoiceCloudRouteSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.VoiceEffectsSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.VoicePlaybackQuerySink
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.VoicePlaybackSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.VoiceQueueSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.VoiceSleepSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.VoiceStatsQuerySink
import au.com.shiftyjelly.pocketcasts.voicecontrol.playback.VoiceVolumeSink
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AndroidAudioRouteMonitor
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AndroidRouteAcquisitionPlatform
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRouteMonitor
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.RouteAcquisition
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.RouteAcquisitionPlatform
import au.com.shiftyjelly.pocketcasts.voicecontrol.route.RoutedOutputPublicationAdapter
import au.com.shiftyjelly.pocketcasts.voicecontrol.tts.AndroidPlatformTtsEngine
import au.com.shiftyjelly.pocketcasts.voicecontrol.tts.TtsEngine
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.OpenWakeWordDetector
import au.com.shiftyjelly.pocketcasts.voicecontrol.wakeword.WakeWordDetector
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.util.Locale
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope

@Module
@InstallIn(SingletonComponent::class)
abstract class VoiceControlModule {

    @Binds abstract fun bindVoiceRecognizer(impl: LfmIntentRouter): VoiceRecognizer

    @Binds abstract fun bindVoicePlaybackSink(impl: PlaybackManagerPlaybackSink): VoicePlaybackSink

    @Binds abstract fun bindVoiceEffectsSink(impl: PlaybackManagerEffectsSink): VoiceEffectsSink

    @Binds abstract fun bindVoiceVolumeSink(impl: AudioManagerVolumeSink): VoiceVolumeSink

    @Binds abstract fun bindVoiceSleepSink(impl: SleepTimerSink): VoiceSleepSink

    @Binds abstract fun bindVoiceChapterSink(impl: PlaybackManagerChapterSink): VoiceChapterSink

    @Binds abstract fun bindVoiceBookmarkSink(impl: PlaybackManagerBookmarkSink): VoiceBookmarkSink

    @Binds abstract fun bindVoiceCloudRouteSink(impl: CloudRouteSink): VoiceCloudRouteSink

    @Binds abstract fun bindCloudAnswerBargeIn(impl: CloudRouteSink): au.com.shiftyjelly.pocketcasts.voicecontrol.playback.CloudAnswerBargeIn

    @Binds abstract fun bindCloudRouteAnalytics(impl: TimberCloudRouteAnalytics): CloudRouteAnalytics

    @Binds abstract fun bindSpeakerCheckAnalytics(impl: au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.TimberSpeakerCheckAnalytics): au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.SpeakerCheckAnalytics

    @Binds abstract fun bindPlaybackContextProvider(impl: PlaybackManagerPlaybackContextProvider): PlaybackContextProvider

    @Binds abstract fun bindVoiceQueueSink(impl: UpNextQueueSink): VoiceQueueSink

    @Binds abstract fun bindVoicePlaybackQuerySink(impl: PlaybackQuerySink): VoicePlaybackQuerySink

    @Binds abstract fun bindVoiceStatsQuerySink(impl: StatsQuerySink): VoiceStatsQuerySink

    @Binds abstract fun bindAudioRouteMonitor(impl: AndroidAudioRouteMonitor): AudioRouteMonitor

    @Binds abstract fun bindExternalMicrophoneStatus(impl: AndroidAudioRouteMonitor): au.com.shiftyjelly.pocketcasts.preferences.voice.ExternalMicrophoneStatus

    @Binds abstract fun bindSetupWakeWordSignal(impl: au.com.shiftyjelly.pocketcasts.voicecontrol.setup.SetupWakeWordRelay): au.com.shiftyjelly.pocketcasts.preferences.voice.SetupWakeWordSignal

    @Binds abstract fun bindSetupDownloadStatus(impl: au.com.shiftyjelly.pocketcasts.voicecontrol.setup.SetupDownloadStatusRelay): au.com.shiftyjelly.pocketcasts.preferences.voice.SetupDownloadStatus

    @Binds abstract fun bindSetupCaptureStatus(impl: au.com.shiftyjelly.pocketcasts.voicecontrol.service.VoiceControlCaptureStateHolder): au.com.shiftyjelly.pocketcasts.preferences.voice.SetupCaptureStatus

    @Binds abstract fun bindSetupMicLevel(impl: au.com.shiftyjelly.pocketcasts.voicecontrol.service.VoiceControlMicLevel): au.com.shiftyjelly.pocketcasts.preferences.voice.SetupMicLevel

    @Binds abstract fun bindMicLevelReader(impl: au.com.shiftyjelly.pocketcasts.voicecontrol.mic.OboeMicLevelReader): au.com.shiftyjelly.pocketcasts.voicecontrol.mic.MicLevelReader

    @Binds abstract fun bindRoutedOutputPublication(impl: RoutedOutputPublicationAdapter): au.com.shiftyjelly.pocketcasts.repositories.playback.RoutedOutputPublication

    @Binds abstract fun bindWakeWordDetector(impl: OpenWakeWordDetector): WakeWordDetector

    @Binds abstract fun bindTranslationStage(impl: GoogleMlKitTranslator): TranslationStage

    companion object {
        @Provides @Singleton
        fun provideSpokenTemplateResolver(
            @ApplicationContext context: android.content.Context,
        ): au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.SpokenTemplateResolver = au.com.shiftyjelly.pocketcasts.voicecontrol.feedback.SpokenTemplateResolver(context)

        @Provides @Singleton
        fun provideCurrentLocale(): () -> Locale = { Locale.getDefault() }

        /**
         * The dispatcher recognition runs on: IO, the engine scope's own dispatcher, so the
         * recognition launch behaves exactly as before while tests can inject their own.
         * Dagger does not apply Kotlin defaults, so this binding is required.
         */
        @Provides
        fun provideVoiceRecognitionDispatcher(): kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.IO

        /**
         * The guided-try startup collector's dispatcher (Default, as before),
         * injectable so tests can drive the collector deterministically.
         * Dagger does not apply Kotlin defaults, so this binding is required.
         */
        @Provides
        @javax.inject.Named("guidedTryStartup")
        fun provideGuidedTryStartupDispatcher(): kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.Default

        /**
         * The engine's teardown job list. UNSCOPED on purpose: each engine must own its own list,
         * or two engines would see and remove each other's jobs. Dagger does not apply Kotlin
         * defaults, so this binding is required for the app to build even though the constructor
         * parameter has a default for Kotlin call sites.
         */
        @Provides
        fun provideUnfinishedProcessingJobList(): java.util.concurrent.CopyOnWriteArrayList<kotlinx.coroutines.Job> = java.util.concurrent.CopyOnWriteArrayList()

        /**
         * One monotonic clock for every voice timing mark, including the early connection's 9s
         * age, so stage differences are real quantities and the two clocks cannot disagree.
         */
        @Provides @Singleton
        fun provideElapsedClockMs(): () -> Long = { android.os.SystemClock.elapsedRealtime() }

        /**
         * The production early-connection opener: one that actually dials the route socket.
         *
         * A default value on an `@Inject` constructor parameter does NOT satisfy Dagger, so
         * without this binding the graph fails to build. It is a real opener rather than null
         * because the early connection is the latency win task 81 exists for; the null path
         * remains reachable by constructing the engine without Hilt in tests.
         */
        @Provides @Singleton
        fun provideEarlyConnectionOpener(
            cloudConfig: au.com.shiftyjelly.pocketcasts.repositories.fingerprint.CloudConfig,
        ): au.com.shiftyjelly.pocketcasts.repositories.cloud.EarlyConnectionOpener {
            val sockets = au.com.shiftyjelly.pocketcasts.repositories.cloud.SocketOpeningEarlyConnections(
                baseUrl = cloudConfig::baseUrl,
                now = { android.os.SystemClock.elapsedRealtime() },
            )
            return sockets.opener
        }

        /**
         * The current route's reported output latency, for the barge-in onset gate's delay
         * anchor. Values are PROVISIONAL estimates per route class — no measured corpus in this
         * repo — re-read on every window so a route change re-anchors without state.
         */
        @Provides @Singleton
        fun provideRouteOutputLatencyMs(
            audioRouteMonitor: au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRouteMonitor,
        ): au.com.shiftyjelly.pocketcasts.voicecontrol.engine.RouteOutputLatencyMs = au.com.shiftyjelly.pocketcasts.voicecontrol.engine.RouteOutputLatencyMs {
            when (audioRouteMonitor.route.value) {
                is au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRoute.Headset -> 20L
                au.com.shiftyjelly.pocketcasts.voicecontrol.route.AudioRoute.BluetoothA2dpOnly -> 150L
                else -> null
            }
        }

        /** The live capture input device id, for the mid-speech input-change discard. */
        @Provides @Singleton
        fun provideCaptureInputDeviceId(
            audioRouteMonitor: au.com.shiftyjelly.pocketcasts.voicecontrol.route.AndroidAudioRouteMonitor,
        ): au.com.shiftyjelly.pocketcasts.voicecontrol.engine.CaptureInputDeviceId = au.com.shiftyjelly.pocketcasts.voicecontrol.engine.CaptureInputDeviceId {
            audioRouteMonitor.captureInputDeviceId()
        }

        /** The RENDERED reference for the barge-in onset gate: what has sounded, never queued PCM. */
        @Provides @Singleton
        fun provideOnsetReferenceProvider(
            playbackBufferRecorder: au.com.shiftyjelly.pocketcasts.voicecontrol.engine.PlaybackBufferRecorder,
        ): au.com.shiftyjelly.pocketcasts.voicecontrol.engine.OnsetReferenceProvider = au.com.shiftyjelly.pocketcasts.voicecontrol.engine.OnsetReferenceProvider {
            playbackBufferRecorder.renderedReference() ?: playbackBufferRecorder.window()
        }

        /**
         * Places an in-progress utterance's sample on the monotonic clock the played reference's
         * positions use: the capture stream's own getTimestamp observation, converted at the
         * utterance onset's accounted stream position plus the sample offset. Null when either
         * the observation or the onset accounting is absent — an absent binding stays absent.
         */
        @Provides @Singleton
        fun provideUtteranceCaptureInstantMs(
            captureHardware: au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CaptureHardware,
        ): au.com.shiftyjelly.pocketcasts.voicecontrol.engine.UtteranceCaptureInstantMs = au.com.shiftyjelly.pocketcasts.voicecontrol.engine.CaptureClockUtteranceInstantMs(captureHardware)

        /**
         * The production reader for the utterance the native VAD is still accumulating, over the
         * capture bridge the rest of the pipeline uses.
         */
        @Provides @Singleton
        fun provideInProgressUtteranceReader(): au.com.shiftyjelly.pocketcasts.voicecontrol.audio.InProgressUtteranceReader = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.NativeInProgressUtteranceReader(
            au.com.shiftyjelly.pocketcasts.voicecontrol.audio.OboeCaptureHardware(),
        )

        @Provides @Singleton
        fun provideCaptureHardware(): CaptureHardware = OboeCaptureHardware()

        @Provides @Singleton
        fun provideRouteAcquisitionPlatform(
            @ApplicationContext context: Context,
            microphoneCapture: MicrophoneCapture,
        ): RouteAcquisitionPlatform = AndroidRouteAcquisitionPlatform(context, microphoneCapture)

        @Provides @Singleton
        fun provideRouteAcquisition(platform: RouteAcquisitionPlatform): RouteAcquisition = RouteAcquisition(platform)

        @Provides @Singleton
        fun provideDeviceSupportedCondition(): DeviceSupportedCondition = DeviceSupportedCondition()

        /**
         * The gate's `models_ready` rule, fed by [ModelDownloadController.state]: `Ready` allows
         * listening, `Failed` blocks it, and a download that has not finished yet is not allowed
         * (voice-control-core.md: voice stays blocked until the models are installed). The gate is
         * what holds a start back while the download runs — and what starts voice when it lands.
         * On onboarding step 3 the rule is `Allowed` without the models
         * ([au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.SetupModelsReadyRule]), and
         * the service itself refuses a start without the verified models (`ensureModelsReady`).
         */
        @Provides @Singleton
        fun provideModelsReadyCondition(
            modelDownloadController: au.com.shiftyjelly.pocketcasts.voicecontrol.download.ModelDownloadController,
            @ApplicationScope scope: CoroutineScope,
        ): ModelsReadyCondition = ModelsReadyCondition.following(modelDownloadController.state, scope)

        @Provides @Singleton
        fun provideSetupAllowsListeningCondition(
            settings: Settings,
            syncManager: au.com.shiftyjelly.pocketcasts.repositories.sync.SyncManager,
            @ApplicationScope scope: CoroutineScope,
        ): SetupAllowsListeningCondition = SetupAllowsListeningCondition(
            settings = settings,
            // Setup is never presented to a signed-in user (SetupLaunch.shouldOpen), so a stored
            // step left behind by one reads as finished and never blocks listening.
            isLoggedIn = { syncManager.isLoggedIn() },
            scope = scope,
        )

        @Provides @Singleton
        fun provideNotOnCallCondition(
            @ApplicationContext context: Context,
        ): NotOnCallCondition {
            // Initial posture from the audio mode: no permission needed, unlike the old
            // TelephonyManager.callState read (see AudioModeCallWatcher).
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val inCall = AudioModeCallWatcher.isCall(am.mode)
            return NotOnCallCondition(isInCall = inCall)
        }

        @Provides @Singleton
        fun provideNotCastingCondition(): NotCastingCondition = NotCastingCondition()

        @Provides @Singleton
        fun provideBatteryOkCondition(
            @ApplicationContext context: Context,
        ): BatteryOkCondition = BatteryOkCondition(
            isPowerSaveMode = (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.isPowerSaveMode == true,
        )

        @Provides @Singleton
        fun provideAppInForegroundCondition(
            foregroundState: ForegroundStateMonitor,
            @ApplicationScope scope: CoroutineScope,
        ): AppInForegroundCondition = AppInForegroundCondition(foregroundState, scope)

        @Provides @Singleton
        fun provideOtherAppPlayingCondition(
            @ApplicationContext context: Context,
            playbackContextMonitor: PlaybackContextMonitor,
            audioFeedbackRenderer: AudioFeedbackRenderer,
            @ApplicationScope scope: CoroutineScope,
        ): OtherAppPlayingCondition = OtherAppPlayingCondition(
            audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager,
            hostIsPlaying = playbackContextMonitor.isHostAudioActive,
            // Our own feedback audio is host audio: without this the gate reads an earcon as a
            // foreign app and closes the microphone seconds after acknowledging a wake word.
            hasEmittedAudio = audioFeedbackRenderer.hasEmittedAudio,
            lastEmittedAtMs = audioFeedbackRenderer.lastEmittedAtMs,
            // THE TYPED PER-CUE OBSERVATION REACHES ITS PRODUCTION CONSUMER HERE. Without this the
            // renderer's verdict would have no reader in production, and an unresolved cue would keep
            // being treated as ended on the strength of the bounded window alone.
            lastCueObservation = audioFeedbackRenderer.lastCueObservation,
            refreshSelfEmission = audioFeedbackRenderer::refreshEarconAttribution,
            scope = scope,
        )

        @Provides @Singleton
        fun provideMicYieldRequest(): MicYieldRequest = MicYieldRequest()

        @Provides @Singleton
        fun provideNotYieldingMicCondition(
            request: MicYieldRequest,
            @ApplicationScope scope: CoroutineScope,
        ): NotYieldingMicCondition = NotYieldingMicCondition(request, scope)

        @Provides @Singleton
        fun provideSignInRequestSignal(): SignInRequestSignal = SignInRequestSignal()

        @Provides
        @Singleton
        fun provideVoiceControlGate(
            playbackContextMonitor: PlaybackContextMonitor,
            settings: Settings,
            deviceSupported: DeviceSupportedCondition,
            modelsReady: ModelsReadyCondition,
            setupAllowsListening: SetupAllowsListeningCondition,
            notOnCall: NotOnCallCondition,
            notCasting: NotCastingCondition,
            batteryOk: BatteryOkCondition,
            appInForeground: AppInForegroundCondition,
            otherAppPlaying: OtherAppPlayingCondition,
            notYieldingMic: NotYieldingMicCondition,
            @ApplicationScope scope: CoroutineScope,
        ): VoiceControlGate {
            val rules: List<VoiceControlRule> = listOf(
                // Setup group
                EnabledByUserCondition(settings, scope),
                deviceSupported,
                // The step-3 wake-word exception sits on the gate's `models_ready` rule, not on
                // the readiness report itself (voice-control-core.md).
                SetupModelsReadyRule(modelsReady, setupAllowsListening, scope),
                setupAllowsListening,
                // Conflicts group — the route does not gate voice control here. Capture eligibility
                // is `MicExposure` in `ListeningModePolicy.resolve`: only `Isolated` permits capture,
                // so `Exposed` (built-in) blocks as well as `NoMic`.
                notOnCall,
                notCasting,
                batteryOk,
                otherAppPlaying,
                notYieldingMic,
                // Context group
                appInForeground,
                PlaybackContextActiveCondition(playbackContextMonitor.context, scope),
            )
            return VoiceControlGate(rules = rules, scope = scope)
        }

        @Provides
        @Singleton
        fun provideEarconPlayer(
            @ApplicationContext context: Context,
            playbackBufferRecorder: PlaybackBufferRecorder,
        ): EarconPlayer = EarconPlayer(context, playbackBufferRecorder)

        @Provides
        @Singleton
        fun provideAudioFeedbackRenderer(
            earconPlayer: EarconPlayer,
            ttsEngine: TtsEngine,
            gracePeriodSignal: au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal,
            pendingConfirmations: PendingConfirmationStore,
        ): AudioFeedbackRenderer = AudioFeedbackRenderer(earconPlayer, ttsEngine, gracePeriodSignal).apply {
            // AN INTERRUPTED READ-BACK CANCELS ITS PENDING CONFIRMATION (voice-intents.md > feedback):
            // the confirmation lasts only while the listener hears the read-back; cut off mid-line,
            // nothing is left to say "yes" to. Matching on the question leaves every other line's
            // interruption alone.
            onResponseInterrupted = { response ->
                // A RESPONSE NAMES ITS OWN PENDING RECORD: a read-back carries the pending_id it
                // asks about, so an interruption cancels THAT record and no other — a successor
                // with the same question text is not its predecessor's casualty.
                val pendingId = (response as? VoiceResponse.Combined)?.pendingConfirmationId
                if (pendingId != null) pendingConfirmations.cancelIfMatching(pendingId)
            }
        }

        /**
         * Supplies the monitor's spoken-pause seam to Dagger.
         *
         * Same reason as the seams below: a default value on an `@Inject` constructor parameter
         * does NOT satisfy Dagger, so without this binding the graph fails to build
         * (`[Dagger/MissingBinding]` for `java.lang.Boolean`, injected at `PlaybackContextMonitor`).
         *
         * It is `false`, the monitor's own default: the injected predicate is how production reports
         * that a stop was a user's spoken pause, and the default keeps that report absent rather than
         * invented. The seam stays on the constructor so a test can present one directly.
         */
        @Provides
        fun provideIsSpokenUserPause(): Boolean = false

        /**
         * Supplies the TTS engine.
         *
         * Provided rather than `@Binds`-bound to an `@Inject` constructor: that constructor takes a
         * synthesizer seam whose type is a nullable function, and a nullable function type is not a
         * binding Dagger can match -- the graph asks for a non-null `Function1<Function1<Boolean,
         * Unit>, TextToSpeech>` and the whole build fails with `[Dagger/MissingBinding]`. Passing the
         * factory here keeps the seam on the constructor (so a test can present its own) without
         * asking Dagger to resolve it.
         *
         * The factory body is what the engine did when the seam was absent: construct a real
         * `TextToSpeech` and report whether initialisation succeeded.
         */
        @Provides
        @Singleton
        fun provideTtsEngine(
            @ApplicationContext context: Context,
            playbackBufferRecorder: PlaybackBufferRecorder,
        ): TtsEngine = AndroidPlatformTtsEngine(
            context,
            playbackBufferRecorder,
        ) { onInitialized ->
            TextToSpeech(context.applicationContext) { status ->
                onInitialized(status == TextToSpeech.SUCCESS)
            }
        }

        /**
         * Supplies the monitor's optional enumeration seam to Dagger.
         *
         * A default value on an `@Inject` constructor parameter does NOT satisfy Dagger: the graph
         * still needs a binding for `Function0<EnumeratedDevices>`, and without this one the whole
         * Hilt graph fails to build (`[Dagger/MissingBinding]` at `hiltJavaCompileDebug`).
         *
         * It returns `null`, which is what the monitor's own default was: "no injected enumeration,
         * use the platform's". Returning an empty enumeration instead would be a behaviour change —
         * it would report that the device offers no outputs and no inputs, and `readAvailability()`
         * is built from this. The seam stays on the constructor so a test can present one directly;
         * `AndroidAudioRouteMonitorTest` does that by constructing the monitor without Hilt.
         */
        @Provides
        fun provideEnumeratedDeviceTypes(): (() -> AndroidAudioRouteMonitor.EnumeratedDevices)? = null

        /**
         * The same-speaker check during the follow-up window (recognition-pipeline.md,
         * "Same-speaker check during grace"). DEBUG BUILDS ONLY: [SpeakerCheckFlag.enabled]
         * is false in release, so a shipped app supplies null and the engine's null default
         * is what runs — no check, no behaviour change. Without this binding Hilt would
         * build a controller for every build (an @Inject constructor injects everywhere),
         * which would turn an unvalidated threshold loose in release.
         *
         * Collaborators arrive on the constructor: the embedder and the model load are the
         * download slice's seam (until that lands the embedder answers null, so every
         * check reads Error and proceeds), and the counts go to [SpeakerCheckAnalytics].
         */
        @Provides
        fun provideSpeakerCheck(
            speakerCheckAnalytics: au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.SpeakerCheckAnalytics,
        ): au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.SpeakerCheckController? = if (au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.SpeakerCheckFlag.enabled) {
            au.com.shiftyjelly.pocketcasts.voicecontrol.speaker.SpeakerCheckController(
                embed = { null },
                loadModel = {},
                analytics = speakerCheckAnalytics,
            )
        } else {
            null
        }

        /**
         * The live capture route, read from the capture stream's own device id. Provided rather than
         * defaulted because this is the observation PR124 requires: without it the monitor can only
         * see device availability, which is not the routing. Null while no capture stream is live,
         * which the monitor reads as "unknown" rather than as "no microphone".
         */
        @Provides
        fun provideCaptureRoutedDeviceId(): (() -> Int?)? = { au.com.shiftyjelly.pocketcasts.voicecontrol.audio.MicrophoneCapture.routedCaptureDeviceId() }

        @Provides
        @Singleton
        fun provideCloudAudioPlayer(
            @ApplicationContext context: Context,
            audioFeedbackRenderer: AudioFeedbackRenderer,
            playbackBufferRecorder: PlaybackBufferRecorder,
            routedOutputObserver: au.com.shiftyjelly.pocketcasts.voicecontrol.route.RoutedOutputObserver,
        ): au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer = au.com.shiftyjelly.pocketcasts.voicecontrol.audio.CloudAudioPlayer(
            context = context,
            playbackBufferRecorder = playbackBufferRecorder,
            // The production connection: the monitor reads what this player observes, so a live stream
            // decides the route instead of the enumerated availability.
            routedOutputObserver = routedOutputObserver,
        ).apply {
            // The cloud answer is audible output, but it is not produced by the feedback
            // renderer — so without this the gate's "we are making sound" stamp goes stale
            // while an answer plays, the answer is read as a foreign app, and the microphone
            // is cut mid-answer. Joining the renderer's existing signal is the systematic fix:
            // the gate keeps one question ("are we the sound?") and gains no cloud special case.
            onPlaybackAudibleChanged = { audible ->
                if (audible) audioFeedbackRenderer.noteAudibleNow()
            }
        }
    }
}
