package au.com.shiftyjelly.pocketcasts.voicecontrol.route

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/** Which Bluetooth transport a candidate microphone is reached over. */
enum class BluetoothTransport {
    /** Classic `HFP`/`SCO`, opened with `AudioManager.startBluetoothSco()`. */
    ClassicSco,

    /** `LE Audio`, selected with `AudioManager.setCommunicationDevice()`. */
    LeAudio,
}

/**
 * A Bluetooth device that is currently output-only and whose microphone must be
 * selected by acquisition before capture is permitted.
 */
data class BluetoothCandidate(
    val deviceId: Int,
    val transport: BluetoothTransport,
)

/** The outcome of an acquisition attempt. */
sealed interface AcquisitionResult {
    /** An external headset microphone is confirmed selected; capture may start. */
    data class Acquired(val deviceId: Int) : AcquisitionResult

    /** Acquisition was abandoned because a gate question blocked or the caller cancelled. */
    data object Cancelled : AcquisitionResult

    /** Acquisition failed, timed out, or could not confirm an external microphone. Routing was released. */
    data class Failed(val reason: String) : AcquisitionResult

    /** The route already exposes an external microphone (or no microphone); nothing to acquire. */
    data object NotNeeded : AcquisitionResult
}

/**
 * The platform operations acquisition performs. Abstracted so the ordering and the
 * "availability is not selection" rules can be unit tested without Android or Oboe.
 *
 * See core `voice-control-core.md` > "Route acquisition" and `arch/android.md` >
 * "Audio Route Detection".
 */
interface RouteAcquisitionPlatform {
    /** Bluetooth devices that are connected but whose microphone is not selected. */
    fun bluetoothCandidates(): List<BluetoothCandidate>

    fun startBluetoothSco()

    fun stopBluetoothSco()

    fun isBluetoothScoOn(): Boolean

    fun setCommunicationDevice(deviceId: Int): Boolean

    fun communicationDeviceId(): Int?

    fun clearCommunicationDevice()

    /** The Android device type for [deviceId], or null when the id does not resolve. */
    fun deviceType(deviceId: Int): Int?

    /** Whether a USB headset (or adapter) output is present; the USB adapter's microphone needs one. */
    fun hasUsbOutput(): Boolean

    /** Opens the input stream without starting it; returns the selected device id. */
    fun openInputStream(): Int

    /** The generation naming the stream just opened, so a later close can be ownership-checked. */
    fun openStreamGeneration(): Long?

    /** Starts the previously opened stream. */
    fun startInputStream(): Boolean

    /**
     * Closes the open stream, only while [generation] is still the current one. A late close for a
     * replaced stream must not delete the replacement's live capture. Idempotent.
     */
    fun closeInputStream(generation: Long?)
}

/**
 * Acquires an external Bluetooth microphone without capturing.
 *
 * A Bluetooth device is output-only until the session selects its microphone, so the
 * route is `Exposed` and capture is blocked. This opens the route, opens the Oboe stream
 * without starting it, and starts capture only when the stream reports a wired, BLE, or
 * `SCO` headset microphone. `TYPE_BUILTIN_MIC`, `kUnspecified`, and unresolvable ids are
 * unconfirmed, so the stream is closed and the route stays blocked.
 *
 * Acquisition is bounded and cancellable: a blocking gate question aborts it, the opened
 * stream is closed, and the acquired routing (`startBluetoothSco()` / communication
 * device) is released on cancellation, failure, and gate loss.
 */
class RouteAcquisition(
    private val platform: RouteAcquisitionPlatform,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val pollIntervalMs: Long = DEFAULT_POLL_MS,
) {

    /** True once this attempt selected routing that [release] must undo. */
    private var routingAcquired = false

    /**
     * True when the CURRENT capture's stream was opened by an acquisition
     * ([performAcquisition]). Set once the acquisition's selection completes (covering both
     * its stream-open and its stream-reuse returns); cleared by [confirmCaptureStream] when
     * a capture opens its own stream, so the flag follows the stream rather than the
     * session. The restart decision reads this: a restart for an
     * acquisition-ridden capture must wait until the acquisition has re-opened the stream,
     * while a wired or already-isolated capture restarts at once.
     */
    var acquiredForCapture = false
        private set
        get() = synchronized(lock) { field }

    /** True when this attempt opened an input stream that it has not handed off yet. */
    private var openedStream = false

    /**
     * WHO opened [openedStream]: the acquisition attempt, or a capture start that slipped in
     * while the attempt was in flight. The refusal of a start releases only what the START
     * opened and, while an attempt is in flight, never the routing — the routing the attempt
     * acquired is the attempt's to undo (see [release]).
     */
    private var openedByCaptureStart = false

    /** Set around a capture-start open so ownership records WHO opened the stream. */
    private var openingFromCaptureStart = false

    /**
     * True while an attempt is inside [performAcquisition] (waiting for selection, then opening
     * its stream). Routing the attempt acquired belongs to it until it ends: a release from
     * another owner while this is set cannot undo it (see [release]).
     *
     * Threads: the acquisition coroutine and the capture-start path (whose refusal undoes its
     * own stream through [releaseCaptureStartOwned]) both run on the service's Main scope. Every mutable field
     * of this class is read and written only inside [lock], so the callers share one consistent
     * view; the guard in [release] is still a check-then-act, but the lock makes the three
     * flags it reads and the cleanup it then runs one atomic step relative to the attempt's own
     * terminal paths.
     *
     * LOCK CONSTRAINT: the synchronized sections call platform methods (stream open/start/
     * close, SCO stop). That is safe only because none of them waits on a callback that could
     * re-enter this class: the Oboe data/error callbacks run inside the capture engine and
     * never touch [RouteAcquisition], and the SCO state broadcast reaches only the route
     * monitor. The Main thread CAN briefly wait here for an IO-thread open or start (the
     * observer's start re-entering while an IO start holds the lock) — a cycle would need the
     * lock holder to wait on Main in turn, which none of the current platform calls do. A
     * future platform call that dispatches to Main (or to any thread that touches this class)
     * and waits for it must NOT be added inside the lock.
     */
    private val lock = Any()
    private var attemptInFlight = false

    /** Device id reported by the stream this attempt opened, reused when capture already started it. */
    private var openedDeviceId: Int = -1

    /** The generation of the stream this attempt opened; names it for an ownership-checked close. */
    private var openedGeneration: Long? = null

    /** True once the opened stream was started and so belongs to the capture engine. */
    private var streamHandedOff = false

    /**
     * True when an acquisition has opened and confirmed a stream that has not been released.
     * The route monitor is debounced, so immediately after acquisition the reported route may
     * still be `BluetoothA2dpOnly`; the service uses this to recognise that the route is
     * already eligible on the strength of the confirmed stream.
     */
    val hasConfirmedStream: Boolean
        get() = synchronized(lock) { openedStream }

    suspend fun acquire(route: AudioRoute, gateAllows: () -> Boolean): AcquisitionResult {
        if (route !is AudioRoute.BluetoothA2dpOnly) return AcquisitionResult.NotNeeded
        val candidate = platform.bluetoothCandidates().firstOrNull()
        if (candidate == null) {
            Timber.w("[RouteAcquisition] no bluetooth candidate for route=%s", route)
            return AcquisitionResult.Failed(REASON_FAILED)
        }
        return acquire(candidate, gateAllows)
    }

    suspend fun acquire(candidate: BluetoothCandidate, gateAllows: () -> Boolean): AcquisitionResult {
        synchronized(lock) { attemptInFlight = true }
        return try {
            performAcquisition(candidate, gateAllows)
        } catch (e: CancellationException) {
            // The attempt ended: its own release is unconditional (see [releaseOwned]);
            // attemptInFlight is cleared in the finally below.
            releaseOwned()
            throw e
        } catch (e: Exception) {
            Timber.w(e, "[RouteAcquisition] route_acquisition_failed: %s", e.message)
            releaseOwned()
            AcquisitionResult.Failed(REASON_FAILED)
        } finally {
            synchronized(lock) { attemptInFlight = false }
        }
    }

    private suspend fun performAcquisition(
        candidate: BluetoothCandidate,
        gateAllows: () -> Boolean,
    ): AcquisitionResult {
        if (candidate.transport == BluetoothTransport.LeAudio) {
            if (!platform.setCommunicationDevice(candidate.deviceId)) {
                releaseOwned()
                return AcquisitionResult.Failed(REASON_FAILED)
            }
            synchronized(lock) { routingAcquired = true }
        }
        if (candidate.transport == BluetoothTransport.ClassicSco) {
            // Route acquisition never writes the audio mode: the NotOnCall gate reads call state
            // from it, and any write here (or on release) could mask a call or a ring.
            platform.startBluetoothSco()
            synchronized(lock) { routingAcquired = true }
        }

        // Wait, bounded, for the platform to actually select the candidate. Presence in
        // getDevices is never selection: only isBluetoothScoOn() / getCommunicationDevice()
        // reporting the candidate counts.
        val selection = withTimeoutOrNull(timeoutMs) {
            var outcome: Selection? = null
            while (outcome == null) {
                outcome = when {
                    !gateAllows() -> Selection.GATE_LOST

                    isSelected(candidate) -> Selection.SELECTED

                    else -> {
                        delay(pollIntervalMs)
                        null
                    }
                }
            }
            outcome
        } ?: Selection.TIMEOUT

        when (selection) {
            Selection.GATE_LOST -> {
                releaseOwned()
                return AcquisitionResult.Cancelled
            }

            Selection.TIMEOUT -> {
                releaseOwned()
                return AcquisitionResult.Failed(REASON_TIMEOUT)
            }

            Selection.SELECTED -> Unit
        }

        // After SELECTED the routing is acquired no matter who opened the stream: if the mode
        // observer started (and handed off) the stream while this attempt waited for
        // selection, that capture still runs on the link this attempt selected, so its
        // restart must wait for an acquisition too.
        synchronized(lock) { acquiredForCapture = true }

        // The mode observer can confirm, start and hand off a stream while this attempt was
        // waiting for selection: the callbacks publish the confirmed route, and the engine starts
        // from that. Opening a second stream here would delete the one the engine is using, and
        // the coordinator would then report "already started" with VAD attached to nothing.
        // Reuse the stream this attempt already owns.
        val reusedDeviceId = synchronized(lock) { if (openedStream) openedDeviceId else -1 }
        if (reusedDeviceId >= 0) {
            return AcquisitionResult.Acquired(reusedDeviceId)
        }

        if (openConfirmedStream() < 0) {
            // The attempt's own terminal path: its routing is released unconditionally.
            releaseOwned()
            return AcquisitionResult.Failed(REASON_FAILED)
        }

        // A gate question may have blocked while the stream was opening; do not start capture then.
        if (!gateAllows()) {
            releaseOwned()
            return AcquisitionResult.Cancelled
        }

        if (!platform.startInputStream()) {
            releaseOwned()
            return AcquisitionResult.Failed(REASON_FAILED)
        }

        return AcquisitionResult.Acquired(
            synchronized(lock) { openedDeviceId },
        )
    }

    private fun isSelected(candidate: BluetoothCandidate): Boolean = when (candidate.transport) {
        BluetoothTransport.ClassicSco -> platform.isBluetoothScoOn()
        BluetoothTransport.LeAudio -> platform.communicationDeviceId() == candidate.deviceId
    }

    /**
     * Marks the stream opened by [acquire] as owned by the capture engine. After this,
     * [release] must not close the stream — the engine tears it down itself, and closing it
     * from here would delete its live capture. Releasing the acquired routing still happens.
     */
    fun handOffStream() {
        synchronized(lock) {
            if (openedStream) streamHandedOff = true
        }
    }

    /**
     * Opens the input stream and starts it only when the device it selected is a wired, BLE,
     * or `SCO` headset microphone. This is the confirmation every capture start goes through,
     * not only acquisition: a wired, BLE, or already-active `SCO` route is classified
     * `Isolated` directly and would otherwise open-and-start whatever Oboe picks — including
     * the built-in microphone. `TYPE_BUILTIN_MIC`, `kUnspecified`, and unresolvable ids fail
     * closed: the stream is closed and no capture starts.
     *
     * Reuses the stream an [Acquired] acquisition already opened and started.
     */
    fun confirmCaptureStream(): Boolean {
        synchronized(lock) {
            if (openedStream) return true
            // A stream opened OUTSIDE an acquisition (this capture-start path) is routing nobody
            // acquired: the flag must follow the stream, so a later restart for this capture does
            // not wait on an acquisition that will never happen. performAcquisition sets it back
            // to true once its selection completes, before either of its Acquired returns.
            acquiredForCapture = false
            openingFromCaptureStart = true
            try {
                if (openConfirmedStream() < 0) {
                    // The start opened no confirmed stream: undo only what THE START did. Its
                    // unconfirmed stream is closed; the routing an in-flight attempt acquired
                    // stays the attempt's, and the attempt undoes it on its own terminal path.
                    releaseCaptureStartOwned()
                    return false
                }
                if (!platform.startInputStream()) {
                    releaseCaptureStartOwned()
                    return false
                }
                return true
            } finally {
                openingFromCaptureStart = false
            }
        }
    }

    /**
     * Opens the input stream and confirms the device it selected is a wired, BLE, or `SCO` headset
     * microphone, recording the ownership fields. Returns the device id, or -1 with the stream
     * released when the selection cannot be confirmed. Acquisition and capture start both go
     * through this one primitive; acquisition additionally rechecks the gate before starting.
     */
    private fun openConfirmedStream(): Int = synchronized(lock) {
        if (openedStream) return@synchronized openedDeviceId
        val deviceId = platform.openInputStream()
        // Only a successful open creates something to close. A negative id means the platform
        // opened nothing, so claiming ownership here would make release() close a stream this
        // attempt never opened — which on the real platform deletes whatever capture exists,
        // including one the engine is running. An open that SUCCEEDED on the wrong device type is
        // still a real stream this attempt owns, so it stays owned and release() closes it.
        openedStream = deviceId >= 0
        openedByCaptureStart = this@RouteAcquisition.openingFromCaptureStart
        openedDeviceId = deviceId
        openedGeneration = if (deviceId >= 0) platform.openStreamGeneration() else null
        streamHandedOff = false
        if (deviceId < 0 || !isConfirmedExternalMicrophone(platform.deviceType(deviceId), platform.hasUsbOutput())) {
            Timber.w(
                "[RouteAcquisition] capture_start_refused: selected device=%d type=%s",
                deviceId,
                platform.deviceType(deviceId),
            )
            return -1
        }
        deviceId
    }

    /**
     * Releases routing this acquisition actually acquired and closes the input stream only
     * while this component still owns it. Once the stream has been handed off (see
     * [handOffStream]) the capture engine owns it and tears it down itself; touching it here
     * would delete the engine's live capture. Idempotent.
     */
    fun release() {
        synchronized(lock) {
            if (attemptInFlight && !openedStream) {
                // ROUTING AN IN-FLIGHT ATTEMPT ACQUIRED IS THE ATTEMPT'S TO UNDO -- but only while
                // it has opened no stream. A capture start refused before any capture existed
                // (confirmCaptureStream's failed open, and the owner's releaseRouting after the
                // refusal) releases "the routing of a start"; while an attempt is waiting for
                // selection nobody else owns that routing. Stopping SCO there flips availability
                // back to BluetoothA2dpOnly -- the surface the attempt started against -- and
                // leaves the attempt polling a link that was just switched off, with its
                // still-set in-flight flag swallowing the very re-trigger that flip produces.
                // The attempt ends and releases its own routing on every terminal path (failure,
                // timeout, gate loss, cancellation: see [releaseOwned]).
                //
                // Once the attempt HAS opened its stream, a foreign release must still run: the
                // stop path reaches [release] while an attempt is in its handed-off tail --
                // applyLiveStop -> release, clearCaptureState -> release and the owner's
                // releaseRouting all fired with attemptInFlight still true and the stream already
                // handed off (observed in the pinned restart cycle, where skipping them left the
                // restart without its routing and the second attach never came).
                return
            }
            releaseOwned()
        }
    }

    /**
     * Undoes what a REFUSED CAPTURE START did: closes the stream the start opened (if it still
     * owns it) and, when no attempt is in flight, the routing of the start. While an attempt IS
     * in flight, the routing is the attempt's — stopping SCO here flips availability back to the
     * surface the attempt started against and swallows the link-up re-trigger that would have
     * completed it. The attempt releases its own routing on every terminal path.
     */
    private fun releaseCaptureStartOwned() = synchronized(lock) {
        if (openedStream && openedByCaptureStart && !streamHandedOff) {
            runCatching { platform.closeInputStream(openedGeneration) }
        }
        openedStream = false
        openedByCaptureStart = false
        streamHandedOff = false
        openedDeviceId = -1
        openedGeneration = null
        if (!attemptInFlight && routingAcquired) {
            routingAcquired = false
            runCatching { platform.stopBluetoothSco() }
            runCatching { platform.clearCommunicationDevice() }
        }
    }

    /**
     * Releases the routing this acquisition actually acquired and closes the input stream
     * while this component still owns it, with no ownership guard: the attempt's own terminal
     * path (its failure, timeout, gate loss or cancellation), and any release at a moment no
     * attempt is in flight.
     */
    private fun releaseOwned() = synchronized(lock) {
        if (openedStream && !streamHandedOff) {
            runCatching { platform.closeInputStream(openedGeneration) }
        }
        openedStream = false
        streamHandedOff = false
        openedDeviceId = -1
        openedGeneration = null
        if (routingAcquired) {
            routingAcquired = false
            runCatching { platform.stopBluetoothSco() }
            runCatching { platform.clearCommunicationDevice() }
        }
    }

    private enum class Selection { SELECTED, GATE_LOST, TIMEOUT }

    companion object {
        internal const val REASON_TIMEOUT = "route_acquisition_timeout"
        internal const val REASON_FAILED = "route_acquisition_failed"

        private const val DEFAULT_TIMEOUT_MS = 3_000L
        private const val DEFAULT_POLL_MS = 50L

        /**
         * Only an external microphone [ExternalMicrophoneRule] keeps confirms acquisition — the one
         * decision, not a private copy. `TYPE_BUILTIN_MIC`, a null (unresolvable) id, and every
         * other type are unconfirmed.
         */
        internal fun isConfirmedExternalMicrophone(deviceType: Int?, hasUsbOutput: Boolean): Boolean =
            deviceType != null && ExternalMicrophoneRule.isExternalMicrophone(deviceType, hasUsbOutput)
    }
}
