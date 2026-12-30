package au.com.shiftyjelly.pocketcasts.voicecontrol.route

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.core.content.ContextCompat
import au.com.shiftyjelly.pocketcasts.preferences.voice.ExternalMicrophoneStatus
import au.com.shiftyjelly.pocketcasts.voicecontrol.diagnostics.VoiceLifecycleDiagnostics.Source
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

@Singleton
class AndroidAudioRouteMonitor @Inject constructor(
    @ApplicationContext context: Context,
    private val gracePeriodSignal: GracePeriodSignal,
    /**
     * Where an owned stream reports its output actually goes, or null when that is not knowable.
     *
     * Enumeration says what COULD be an output; this says what one IS routed to, so it is the stronger
     * input when present. It is a provider rather than a value because the answer belongs to whichever
     * stream is live, and it is nullable because an unknown route must stay unknown: treating a missing
     * answer as the speaker would be a claim the platform has not made.
     */
    private val routedOutputObserver: RoutedOutputObserver? = null,
    /**
     * The device types the platform offers, injectable so a test can present an available device that
     * no stream is routed to — the case that distinguishes the two surfaces.
     */
    private val enumeratedDeviceTypes: (() -> EnumeratedDevices)? = null,
    /**
     * The device id the live capture stream is routed to, or null when no capture route is observed.
     * A provider, because the answer belongs to whichever stream is live.
     */
    private val captureRoutedDeviceId: (() -> Int?)? = null,
    /**
     * The scope the debounced route read runs on. Production injects the application-lifetime scope
     * (the monitor is a process-lifetime singleton); a test passes a scope it cancels in teardown,
     * so a pending read cannot fire detached after the test class ends. The lifetime is owned by
     * whoever supplies the scope.
     */
    @RouteMonitorScope private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
) : AudioRouteMonitor,
    ExternalMicrophoneStatus {

    /**
     * Output and input types the platform enumerates, as one value so they cannot be read apart,
     * plus the input devices' IDs so a device observed on the live capture stream can be resolved to
     * its type. The pair is needed because the capture observation is an ID while routing wants a
     * type; keeping them together is what lets the observation be used without a second enumeration.
     */
    data class EnumeratedDevices(
        val outputs: List<Int>,
        val inputs: List<Int>,
        val inputIds: List<Int> = emptyList(),
        /**
         * The inputs' product names, in the same order as [inputs]: the name setup's headset step
         * shows for a connected external microphone. A test's injected enumeration may leave it out,
         * which reads as a connected microphone with a blank name.
         */
        val inputNames: List<String> = emptyList(),
    ) {
        /** The type of the observed capture device, or null when it is not among the enumerated ones. */
        fun typeOfInput(deviceId: Int): Int? {
            val index = inputIds.indexOf(deviceId)
            return if (index >= 0 && index < inputs.size) inputs[index] else null
        }
    }
    private val appContext: Context = context
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mutableRoute = MutableStateFlow(readRoute())
    private val mutableAvailability = MutableStateFlow(readAvailability(enumerated()))
    private val mutableExternalMicrophoneName = MutableStateFlow(externalMicrophoneName(enumerated()))

    // PROCESS LIFETIME, DELIBERATELY WITHOUT A TEARDOWN OWNER. This monitor is a process-lifetime
    // singleton: it never unregisters registerAudioDeviceCallback, addOnCommunicationDeviceChangedListener
    // or its receiver, because it observes the route for the app's whole life, across sessions. The
    // debounced read below therefore has an owner -- the process, via the injected application scope --
    // and wiring a cancel into service teardown would CREATE a defect: a service stop would freeze the
    // route the next session reads. A test's different lifetime is handled where it belongs: the test
    // supplies its own scope and cancels it in teardown.
    private var debounceJob: Job? = null

    // The route read and write are serialized: publications arrive on the publisher's thread
    // (PlaybackManager's event dispatcher, CloudAudioPlayer's heartbeat) alongside main-thread
    // device callbacks and the debounced job. Without a lock a slower stale read can overwrite a
    // fresher one and leave a phantom route until the next event.
    private val routeLock = Any()

    // Bluetooth devices are enumerated incrementally — output first, then input.
    // A 500ms debounce prevents transient Headset(hasMicrophone=false) → NoMic
    // from killing the engine during the connection gap.
    override val route: StateFlow<AudioRoute> = mutableRoute.asStateFlow()
    override val availability: StateFlow<AudioRoute> = mutableAvailability.asStateFlow()
    override val name: StateFlow<String?> = mutableExternalMicrophoneName.asStateFlow()

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            onDevicesChanged()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            onDevicesChanged()
        }
    }

    // The enumerated device set is unchanged when the session *selects* a microphone, so the
    // device callback above never fires for these. Without them the route stays on the candidate
    // (`BluetoothA2dpOnly` → `Exposed`) even after SCO/BLE selection, and the gate has no new
    // route to act on.
    private val communicationDeviceListener = AudioManager.OnCommunicationDeviceChangedListener {
        refreshRouteNow(Source.CommunicationDevice)
    }

    @Suppress("DEPRECATION") // SCO state has no replacement broadcast; the actions are deprecated, not unused
    private val scoStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED ||
                intent.action == AudioManager.ACTION_SCO_AUDIO_STATE_CHANGED
            ) {
                refreshRouteNow(Source.ScoState)
            }
        }
    }

    /**
     * The device-event entry point, as the system invokes it.
     *
     * Kept internal so a test can deliver the event Android would deliver and observe the production
     * debounce, route read and privacy closure that follow — the connection cannot be exercised from
     * outside the process otherwise, and a test that assigns its own callback would only prove that a
     * callback does what it says.
     */
    internal fun onDevicesChanged() = scheduleRouteUpdate()

    /**
     * The USER'S connected devices, as a comparable identity (output types, input types, input
     * ids). Our own microphone selection and release never change the enumerated list, and the
     * SCO link state is read separately by [readAvailability] — so this changes only when the
     * user's devices actually connect or disconnect (voice-control-core.md > Route acquisition:
     * a device trigger is the user's devices changing, never routing the app selects or
     * releases).
     */
    fun connectedDeviceIdentity(): String {
        val devices = enumerated()
        return devices.outputs.joinToString(",") + "|" +
            devices.inputs.joinToString(",") + "|" +
            devices.inputIds.joinToString(",")
    }

    /**
     * The USER'S eligible INPUT devices only, as a comparable identity: the device IDs of
     * EXTERNAL MICROPHONES ([ExternalMicrophoneRule.isExternalMicrophone] — wired, USB, Bluetooth SCO, BLE), sorted,
     * outputs and built-in inputs excluded. This is what the restart-budget settle rule
     * compares — a different microphone of the same type is a different device, an output-only
     * change is not an input change, and the always-present built-in mic is never a change
     * (a SCO release blip that leaves the built-in set behind must not re-arm on its own).
     */
    fun connectedInputIdentity(): String {
        val devices = enumerated()
        return devices.inputIds
            .filter { id -> devices.typeOfInput(id)?.let { ExternalMicrophoneRule.isExternalMicrophone(it, hasUsbOutput()) } == true }
            .sorted()
            .joinToString(",")
    }

    private fun scheduleRouteUpdate() {
        // The event is the fact; the route read is the derived value. Bluetooth devices enumerate
        // incrementally, so reading immediately can catch a transient Headset(noMic) — that is what the
        // debounce is for. Ending grace is not derived from the read: the privacy closure is the owning
        // transition and is taken here, once per event, against the window current when that event
        // arrived — waiting on the debounce would defer it, and a burst cancels the pending job, so a
        // burst cannot defer it either.
        gracePeriodSignal.onAudioRouteChanged(Source.Devices)

        debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(DEBOUNCE_MS)
            synchronized(routeLock) {
                mutableRoute.value = readRoute()
                refreshAvailability()
            }
        }
    }

    // Selection changes are discrete and leave the device list untouched, so they need no
    // debounce: the route is re-read from the selected state immediately.
    private fun refreshRouteNow(source: Source) {
        synchronized(routeLock) {
            refreshRouteLocked(source)
        }
    }

    private fun refreshRouteLocked(source: Source) {
        debounceJob?.cancel()
        val previousRoute = mutableRoute.value
        mutableRoute.value = readRoute()
        // SELECTION AND SCO STATE CHANGE AVAILABILITY TOO: readAvailability() reads the selected
        // communication device and the live SCO link, and neither touches the enumerated device list
        // -- so without this refresh the eligibility surface keeps the pre-selection answer forever
        // (connected AirPods stay BluetoothA2dpOnly -> Exposed after acquisition selects them, and the
        // listening mode can never leave Off).
        refreshAvailability()
        // Close grace only when the read route actually changed. A playback observation (playback
        // start, pause, a config change) that leaves the route where it was is not an audio route
        // change: a spoken "pause" executing inside its own 30-second window must not end that
        // window. Nor is losing or regaining the playback evidence: a pause publishes null and the
        // read falls back to Unknown (known -> Unknown), and a resume goes Unknown -> known; both
        // are inside the window and neither is a route change. A playback observation closes the
        // window only when BOTH the previous and the new route are known and differ (our playback
        // moved to the speaker mid-play) — a privacy close exactly like any other route change.
        val closes = if (source == Source.PlaybackObservation) {
            previousRoute != AudioRoute.Unknown && mutableRoute.value != AudioRoute.Unknown &&
                previousRoute != mutableRoute.value
        } else {
            true
        }
        if (closes) {
            gracePeriodSignal.onAudioRouteChanged(source)
        }
    }

    /**
     * Publishes the external microphone acquisition has just confirmed selected. The device list
     * does not change when the session selects a microphone, so the callbacks may not fire before
     * the gate must know; acquisition already verified the selected device, so this is the
     * authority. Emitting here lets the mode leave `Off` (capture is governed) and makes a later
     * blocker produce a new mode emission that stops capture.
     */
    fun onExternalMicrophoneConfirmed() {
        // The same boundary refreshRouteNow uses: a debounce job already inside the lock can
        // overwrite the confirmed route with a stale read, which is the race routeLock exists to
        // stop; this write also publishes the mic name, so it must not interleave with it.
        synchronized(routeLock) {
            debounceJob?.cancel()
            mutableRoute.value = AudioRoute.Headset(hasMicrophone = true)
            // The confirmed selection is also availability's newest answer -- see refreshRouteNow().
            refreshAvailability()
        }
        gracePeriodSignal.onAudioRouteChanged(Source.Acquisition)
    }

    init {
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, null)
        audioManager.addOnCommunicationDeviceChangedListener(
            ContextCompat.getMainExecutor(context),
            communicationDeviceListener,
        )
        ContextCompat.registerReceiver(
            context,
            scoStateReceiver,
            scoStateFilter(),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // THE OBSERVATION'S RETURN IS THE EVENT. A route read can legitimately answer
        // Unknown (no routed stream, no selected communication device, no SCO link), and
        // the platform fires no callback when that evidence comes back: the device list has
        // not changed, so AudioDeviceCallback stays silent. When a stream publishes its
        // routing (or releases it), the slot's change re-reads the route immediately -- the
        // Pixel incident was an Unknown that stuck for 36 minutes because nothing re-read
        // it after a SCO teardown's transient answer.
        routedOutputObserver?.onChange = { refreshRouteNow(Source.PlaybackObservation) }
    }

    @Suppress("DEPRECATION") // SCO state has no replacement broadcast; the actions are deprecated, not unused
    private fun scoStateFilter(): IntentFilter = IntentFilter().apply {
        addAction(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
        addAction(AudioManager.ACTION_SCO_AUDIO_STATE_CHANGED)
    }

    @Suppress("DEPRECATION") // isBluetoothScoOn deprecated in API 34; used to distinguish enumerated-but-inactive SCO
    private fun readRoute(): AudioRoute {
        // THE OBSERVATION IS THE STRONGER INPUT, AND ITS ABSENCE IS THE MISSING ANSWER. When a live
        // stream reports what it is routed to, that overrides enumeration: enumeration says what COULD
        // be, the observation says what IS. When no stream reports -- the paired-but-inactive case --
        // the route is Unknown, because substituting availability for an observation would impose
        // headset setup on a session that may be using the speaker. the paired-vs-routed rule, and it is what makes
        // "paired" different from "routed".
        routedOutputObserver?.current()?.let { routed ->
            val devices = enumerated()
            // The observed CAPTURE input, resolved through the same enumeration: classifyRoute needs a
            // TYPE, and the observation carries an ID.
            val captureType = captureRoutedDeviceId?.invoke()?.let { devices.typeOfInput(it) }
            return classifyRoute(
                outputDeviceTypes = listOf(routed),
                inputDeviceTypes = devices.inputs,
                bluetoothScoActive = audioManager.isBluetoothScoOn,
                bleCommunicationDeviceSelected = audioManager.communicationDevice?.type ==
                    AudioDeviceInfo.TYPE_BLE_HEADSET,
                captureInputType = captureType,
                outputIsObserved = true,
            )
        }
        // A SELECTED COMMUNICATION DEVICE IS AN OBSERVATION TOO. The platform established that routing
        // when the session selected the device; it does not need a live stream to be true, and treating
        // its absence as "no answer" would drop the route to Unknown during the BLE-selection moment the
        // acquisition flow depends on.
        val selected = audioManager.communicationDevice
        if (selected != null) {
            val devices = enumerated()
            return classifyRoute(
                outputDeviceTypes = listOf(selected.type),
                inputDeviceTypes = devices.inputs,
                bluetoothScoActive = audioManager.isBluetoothScoOn,
                bleCommunicationDeviceSelected = selected.type == AudioDeviceInfo.TYPE_BLE_HEADSET,
                captureInputType = captureRoutedDeviceId?.invoke()?.let { devices.typeOfInput(it) },
                outputIsObserved = true,
            )
        }
        // AN OPEN SCO LINK IS AN OBSERVED ACQUISITION, NOT AN ENUMERATION. BluetoothScoOn is the
        // platform reporting that the session HAS the headset link up -- that is the acquired input, so
        // it answers the route question the same way a live stream does. It is deliberately NOT reached
        // from the enumerated device list: an SCO device merely PRESENT in the list is availability.
        if (audioManager.isBluetoothScoOn) {
            val devices = enumerated()
            // Classified through the same function so the observed capture input and the enumerated
            // input set are both accounted for rather than hard-coded here.
            return classifyRoute(
                // The OBSERVED fact is the SCO link itself. Passing the ENUMERATED outputs here would
                // let an available wired/BLE output out-rank the live link, which is enumeration posing
                // as routing evidence -- the substitution this surface exists to prevent.
                outputDeviceTypes = listOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO),
                inputDeviceTypes = devices.inputs,
                bluetoothScoActive = true,
                captureInputType = captureRoutedDeviceId?.invoke()?.let { devices.typeOfInput(it) },
                outputIsObserved = true,
            )
        }
        // NO OBSERVATION, NO ANSWER. With no live routed stream, no selected communication device and no
        // open SCO link there is no routing the platform has established, and substituting ENUMERATION
        // for that missing answer is exactly the availability-as-acquisition inference the availability-vs-acquisition fix removed.
        // The route stays Unknown; `availability` is the separate enumeration-based surface the setup
        // decision reads, so an acquisition that still needs to proceed reads THAT.
        return AudioRoute.Unknown
    }

    /**
     * True when the LIVE capture input is positively identified as one the sharing rule keeps
     * (the voice-recording-uploads spec): the selected input device is resolved from the real
     * platform enumeration and handed to [ExternalMicrophoneRule]. Headsets — wired, USB or Bluetooth —
     * are kept; the built-in microphone, a standalone USB microphone and unknown types are
     * discarded. The class that would narrow Bluetooth further is never read, so the app needs no
     * Bluetooth permission to make this call. Anything that cannot be resolved — no observed
     * capture device, unknown type — is NOT identified, so the answer is false: the rule fails
     * closed.
     */
    fun identifiesShareableInput(): Boolean {
        val deviceId = captureRoutedDeviceId?.invoke() ?: return false
        val device = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.id == deviceId } ?: return false
        return ExternalMicrophoneRule.isExternalMicrophone(device.type, hasUsbOutput())
    }

    /** The live capture input device id the platform reports routed; null when unobserved. */
    fun captureInputDeviceId(): Int? = captureRoutedDeviceId?.invoke()

    /** Whether a USB headset (or adapter) output is among the enumerated outputs. */
    private fun hasUsbOutput(): Boolean = enumerated().outputs.any { it.isUsbHeadsetOutput() }

    /** The injected enumeration when present, otherwise the platform's. */
    private fun enumerated(): EnumeratedDevices = enumeratedDeviceTypes?.invoke() ?: run {
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        EnumeratedDevices(
            outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type },
            inputs = inputs.map { it.type },
            inputIds = inputs.map { it.id },
            inputNames = inputs.map { it.productName?.toString() ?: "" },
        )
    }

    /**
     * Reads the availability surface and the external microphone's name from one enumeration, so
     * the two answers cannot disagree about the same device list.
     */
    private fun refreshAvailability() {
        val devices = enumerated()
        mutableAvailability.value = readAvailability(devices)
        mutableExternalMicrophoneName.value = externalMicrophoneName(devices)
    }

    /** What the system offers, for setup and discovery. Never used to derive [route]. */
    @Suppress("DEPRECATION") // isBluetoothScoOn deprecated in API 34; used to distinguish enumerated-but-inactive SCO
    private fun readAvailability(devices: EnumeratedDevices): AudioRoute {
        return classifyRoute(
            outputDeviceTypes = devices.outputs,
            inputDeviceTypes = devices.inputs,
            // SCO I/O devices are enumerated for AirPods even when the SCO link is off
            // (A2DP music path). Only treat BT as a live headset mic when SCO is actually on.
            bluetoothScoActive = audioManager.isBluetoothScoOn,
            // For BLE, an enumerated input is not a selected one. getCommunicationDevice() is
            // the selection; presence in getDevices(INPUTS) never counts on its own.
            bleCommunicationDeviceSelected = audioManager.communicationDevice?.type == AudioDeviceInfo.TYPE_BLE_HEADSET,
        )
    }

    internal companion object {
        /** The debounce before a device-change event is read: Bluetooth enumerates incrementally. */
        internal const val DEBOUNCE_MS = 500L

        /**
         * The name of the connected external microphone — the first enumerated input of an
         * external microphone type ([isExternalMicrophone]) — or null when none is connected. A
         * connected device may report a blank name; null is "none", blank is "connected, unnamed".
         *
         * Setup's headset step reads this so its connected label comes from the same device list
         * the voice gate listens through, never a second enumeration.
         */
        fun externalMicrophoneName(devices: EnumeratedDevices): String? {
            val hasUsbOutput = devices.outputs.any { it.isUsbHeadsetOutput() }
            val index = devices.inputs.indexOfFirst { ExternalMicrophoneRule.isExternalMicrophone(it, hasUsbOutput) }
            return if (index >= 0) devices.inputNames.getOrElse(index) { "" } else null
        }

        /**
         * The OBSERVED-ROUTE classifier: the observation of what is routed decides, and enumeration is
         * not consulted as routing evidence. The output types here are the observed ones (a live routed
         * stream, a selected communication device, or an open SCO link), so the first matching observed
         * output names the route; whether its microphone is usable is answered by the OBSERVED capture
         * input alone -- an enumerated wired input must not promote an observed speaker or A2DP route to
         * a headset, which is the availability-as-acquisition inference the availability-vs-acquisition fix removed.
         */
        private fun classifyObservedRoute(
            outputDeviceTypes: List<Int>,
            captureInputType: Int?,
        ): AudioRoute {
            val hasUsbOutput = outputDeviceTypes.any { it.isUsbHeadsetOutput() }
            val hasWiredOutput = outputDeviceTypes.any { it.isWiredHeadsetOutput() }
            val hasBleOutput = outputDeviceTypes.any { it.isBleHeadset() }
            // The OBSERVED capture input is external when [ExternalMicrophoneRule] keeps it: an observed
            // TYPE_BLUETOOTH_SCO capture IS the headset microphone, not a contradiction of it.
            val observedCaptureIsExternal = captureInputType?.let {
                ExternalMicrophoneRule.isExternalMicrophone(it, hasUsbOutput)
            } == true
            return when {
                // The observed output names the route; the observed capture input alone decides whether
                // its microphone is usable.
                hasWiredOutput || hasBleOutput ->
                    AudioRoute.Headset(hasMicrophone = observedCaptureIsExternal)

                // LIVE-OUTPUT PRECEDENCE: an explicitly observed speaker or A2DP output keeps its own
                // route even while the SCO link is open -- the SCO fact arrives as an observed OUTPUT
                // type, never as a global override, so it cannot out-rank what a stream reports.
                outputDeviceTypes.any { it == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER } -> AudioRoute.Speaker

                // An observed A2DP output keeps its own output even when a headset capture input is
                // observed: the route is what is routed, not what the input implies.
                outputDeviceTypes.any { it == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP } ->
                    AudioRoute.BluetoothA2dpOnly

                // An observed SCO output (the open-SCO fallback passes exactly this) IS the observed
                // acquisition: the headset microphone is in use unless a capture observation contradicts
                // it.
                outputDeviceTypes.any { it == AudioDeviceInfo.TYPE_BLUETOOTH_SCO } ->
                    AudioRoute.Headset(
                        // An observed SCO capture (wired, BLE or SCO) decides; with NO capture
                        // observation the open link itself is the acquisition evidence, as main
                        // treated live SCO.
                        hasMicrophone = captureInputType?.let {
                            ExternalMicrophoneRule.isExternalMicrophone(it, hasUsbOutput)
                        } ?: true,
                    )

                else -> AudioRoute.Unknown
            }
        }

        fun classifyRoute(
            outputDeviceTypes: List<Int>,
            inputDeviceTypes: List<Int>,
            bluetoothScoActive: Boolean = false,
            bleCommunicationDeviceSelected: Boolean = false,
            /**
             * The TYPE of the device the live capture stream is OBSERVED on, or null when no capture
             * route is observed. My branch's addition: an observation is stronger than enumeration, so
             * when it is present it decides whether a headset route has a USABLE microphone.
             */
            captureInputType: Int? = null,
            /**
             * Whether the OUTPUT types were OBSERVED (a live routed stream, a selected communication
             * device, or an open SCO link) rather than enumerated. The two classifications are
             * SEPARATE: with an observation the output names the route and enumeration is never
             * routing evidence; without one this function is the availability classifier and main's
             * enumeration rules stand.
             */
            outputIsObserved: Boolean = false,
        ): AudioRoute {
            if (outputIsObserved) {
                return classifyObservedRoute(
                    outputDeviceTypes = outputDeviceTypes,
                    captureInputType = captureInputType,
                )
            }
            val hasUsbOutput = outputDeviceTypes.any { it.isUsbHeadsetOutput() }
            // The platform auto-selects a wired headset input, a USB headset, and the USB-C
            // adapter (only with a USB output — the rule decides, so a standalone USB
            // microphone with playback on the speaker stays a speaker). Bluetooth still needs
            // selection below: the rule keeps SCO and BLE inputs, but enumeration is not
            // selection.
            val keptInput = inputDeviceTypes.any {
                it.isAutoSelectedExternalMicrophone() ||
                    (it == AudioDeviceInfo.TYPE_USB_DEVICE && ExternalMicrophoneRule.isExternalMicrophone(it, hasUsbOutput))
            }
            val hasBleInput = inputDeviceTypes.any { it.isBleHeadset() }
            val hasWiredOutput = outputDeviceTypes.any { it.isWiredHeadsetOutput() }
            val hasBleOutput = outputDeviceTypes.any { it.isBleHeadset() }
            val hasBleDevice = hasBleInput || hasBleOutput
            val hasA2dp = outputDeviceTypes.any { it == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
            val hasScoDevices = outputDeviceTypes.any { it == AudioDeviceInfo.TYPE_BLUETOOTH_SCO } ||
                inputDeviceTypes.any { it == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }

            return when {
                keptInput -> AudioRoute.Headset(hasMicrophone = true)

                // For BLE only getCommunicationDevice() proves selection; an enumerated input
                // is not a selected one.
                hasBleDevice && bleCommunicationDeviceSelected ->
                    AudioRoute.Headset(hasMicrophone = true)

                // A wired output with no wired microphone (headphones) exposes no mic and
                // cannot be acquired; it stays NoMic.
                hasWiredOutput -> AudioRoute.Headset(
                    // The observed capture input decides when it is present; main's enumeration rule
                    // stands when no observation exists.
                    hasMicrophone = captureInputType?.let {
                        ExternalMicrophoneRule.isExternalMicrophone(it, hasUsbOutput)
                    } == true,
                )

                // A BLE device whose microphone the session has not selected yet is an
                // acquirable candidate: LE Audio selection (setCommunicationDevice) turns
                // it into an Isolated headset. It must not collapse to NoMic.
                hasBleDevice -> AudioRoute.BluetoothA2dpOnly

                // Classic BT with a live SCO link — mic is on the headset.
                (hasScoDevices || hasA2dp) && bluetoothScoActive ->
                    AudioRoute.Headset(hasMicrophone = true)

                // A2DP (and/or enumerated-but-inactive SCO) — acquisition must open SCO
                // before capture, otherwise Oboe binds the phone bottom mic.
                hasA2dp || hasScoDevices -> AudioRoute.BluetoothA2dpOnly

                outputDeviceTypes.any { it == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER } -> AudioRoute.Speaker

                else -> AudioRoute.Unknown
            }
        }

        private fun Int.isWiredOrBleHeadsetOutput(): Boolean {
            return this == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                this == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                isBleHeadset()
        }

        private fun Int.isWiredHeadsetOutput(): Boolean {
            return this == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                this == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                this == AudioDeviceInfo.TYPE_USB_HEADSET ||
                this == AudioDeviceInfo.TYPE_USB_DEVICE
        }

        private fun Int.isBleHeadset(): Boolean {
            return this == AudioDeviceInfo.TYPE_BLE_HEADSET
        }
    }
}
