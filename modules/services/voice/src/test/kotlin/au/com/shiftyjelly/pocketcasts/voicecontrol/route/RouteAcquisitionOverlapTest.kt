package au.com.shiftyjelly.pocketcasts.voicecontrol.route

import android.media.AudioDeviceInfo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Acquisition and capture startup share one owner.
 *
 * Selection callbacks publish the confirmed route while an acquisition is still polling, so the
 * mode observer can confirm, start and hand off a stream first. If the pending attempt then opens
 * a second stream it deletes the first one and its VAD processor, and the engine coordinator
 * reports "already started" with VAD attached to nothing. The attempt must reuse the stream.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RouteAcquisitionOverlapTest {
    private class Hardware : RouteAcquisitionPlatform {
        override fun hasUsbOutput(): Boolean = false

        var selected = false
        var opens = 0

        /** What the next open returns; the link being down makes the selection built-in. */
        var nextOpenedDeviceId = 24

        var stopScoCalls = 0
        var clearCommunicationDeviceCalls = 0
        var closeCalls = 0
        val deviceTypes = mutableMapOf(24 to AudioDeviceInfo.TYPE_BLUETOOTH_SCO)

        override fun bluetoothCandidates() = emptyList<BluetoothCandidate>()
        override fun startBluetoothSco() = Unit
        override fun stopBluetoothSco() {
            stopScoCalls++
            selected = false
        }
        override fun isBluetoothScoOn() = selected
        override fun setCommunicationDevice(deviceId: Int) = true
        override fun communicationDeviceId(): Int? = null
        override fun clearCommunicationDevice() {
            clearCommunicationDeviceCalls++
        }
        override fun deviceType(deviceId: Int) = deviceTypes[deviceId]
        override fun openInputStream(): Int {
            opens++
            return nextOpenedDeviceId
        }

        override fun startInputStream() = true
        override fun openStreamGeneration(): Long? = null

        override fun closeInputStream(generation: Long?) {
            closeCalls++
        }
    }

    @Test
    fun `pending acquisition reuses the stream the mode observer already handed off`() = runTest {
        val hardware = Hardware()
        val acquisition = RouteAcquisition(hardware, timeoutMs = 1000, pollIntervalMs = 50)
        val pending = launch {
            acquisition.acquire(BluetoothCandidate(24, BluetoothTransport.ClassicSco)) { true }
        }
        runCurrent()

        // The selection callback publishes Headset before acquisition's next poll, so the mode
        // observer confirms and hands off a stream while the attempt is still waiting.
        hardware.selected = true
        assertTrue(acquisition.confirmCaptureStream())
        acquisition.handOffStream()
        assertEquals(1, hardware.opens)

        advanceTimeBy(50)
        runCurrent()
        pending.join()

        assertEquals(
            "a pending acquisition must reuse the stream already handed to the engine",
            1,
            hardware.opens,
        )
    }

    @Test
    fun `a refused start does not undo the routing an in-flight attempt acquired`() = runTest {
        // Broadcast-first: the user says "start recording" while the SCO link is still down.
        // The attempt starts SCO and polls for the link; a capture start that slips in between
        // opens a real stream, but the selection it reports is the built-in microphone.
        val hardware = Hardware().apply {
            selected = false
            nextOpenedDeviceId = 7
            deviceTypes[7] = AudioDeviceInfo.TYPE_BUILTIN_MIC
        }
        val acquisition = RouteAcquisition(hardware, timeoutMs = 1000, pollIntervalMs = 50)
        val pending = launch {
            acquisition.acquire(BluetoothCandidate(24, BluetoothTransport.ClassicSco)) { true }
        }
        runCurrent()

        assertFalse("the built-in stream is not a confirmed microphone", acquisition.confirmCaptureStream())
        assertEquals("the refusal closes the stream the start opened", 1, hardware.closeCalls)
        assertEquals(
            "the refusal must not stop the SCO the attempt is polling for: that flips " +
                "availability back under it and swallows the link-up re-trigger",
            0,
            hardware.stopScoCalls,
        )
        assertEquals(0, hardware.clearCommunicationDeviceCalls)

        // The link comes up; the attempt completes and opens its own confirmed stream.
        hardware.selected = true
        hardware.nextOpenedDeviceId = 24
        advanceTimeBy(50)
        runCurrent()
        pending.join()

        assertEquals(
            "the attempt survives the refusal and captures once the link is up",
            2,
            hardware.opens,
        )
    }
}
