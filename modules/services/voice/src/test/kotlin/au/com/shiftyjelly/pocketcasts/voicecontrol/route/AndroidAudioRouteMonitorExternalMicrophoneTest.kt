@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package au.com.shiftyjelly.pocketcasts.voicecontrol.route

import android.content.Context
import android.media.AudioDeviceInfo
import androidx.test.core.app.ApplicationProvider
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.signals.GracePeriodSignal
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The external microphone name setup's headset step shows: the product name of the first
 * enumerated external microphone input (wired, Bluetooth SCO or BLE), or none when no such input
 * is connected. One device list answers both the gate's availability and this name.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidAudioRouteMonitorExternalMicrophoneTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `the name is the connected external microphone's product name`() {
        val name = AndroidAudioRouteMonitor.externalMicrophoneName(
            AndroidAudioRouteMonitor.EnumeratedDevices(
                outputs = listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_WIRED_HEADSET),
                inputs = listOf(AudioDeviceInfo.TYPE_BUILTIN_MIC, AudioDeviceInfo.TYPE_WIRED_HEADSET),
                inputNames = listOf("Phone", "Pixel Buds"),
            ),
        )

        assertEquals("Pixel Buds", name)
    }

    @Test
    fun `a bluetooth sco input is an external microphone with a name`() {
        val name = AndroidAudioRouteMonitor.externalMicrophoneName(
            AndroidAudioRouteMonitor.EnumeratedDevices(
                outputs = listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP),
                inputs = listOf(AudioDeviceInfo.TYPE_BUILTIN_MIC, AudioDeviceInfo.TYPE_BLUETOOTH_SCO),
                inputNames = listOf("Phone", "AirPods Pro"),
            ),
        )

        assertEquals("AirPods Pro", name)
    }

    @Test
    fun `no external microphone input reads as no name`() {
        val name = AndroidAudioRouteMonitor.externalMicrophoneName(
            AndroidAudioRouteMonitor.EnumeratedDevices(
                outputs = listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER),
                inputs = listOf(AudioDeviceInfo.TYPE_BUILTIN_MIC),
                inputNames = listOf("Phone"),
            ),
        )

        assertNull(name)
    }

    @Test
    fun `a connected external microphone with a blank product name reads as blank not as none`() {
        val name = AndroidAudioRouteMonitor.externalMicrophoneName(
            AndroidAudioRouteMonitor.EnumeratedDevices(
                outputs = listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_WIRED_HEADSET),
                inputs = listOf(AudioDeviceInfo.TYPE_BUILTIN_MIC, AudioDeviceInfo.TYPE_WIRED_HEADSET),
                inputNames = listOf("Phone", ""),
            ),
        )

        assertEquals("", name)
    }

    @Test
    fun `the monitor starts with the connected microphone's name and follows a device change`() = runTest {
        val devices = AtomicReference(
            AndroidAudioRouteMonitor.EnumeratedDevices(
                outputs = listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER),
                inputs = listOf(AudioDeviceInfo.TYPE_BUILTIN_MIC),
                inputNames = listOf("Phone"),
            ),
        )
        val monitor = AndroidAudioRouteMonitor(
            context = context,
            gracePeriodSignal = GracePeriodSignal(),
            enumeratedDeviceTypes = { devices.get() },
            scope = backgroundScope,
        )
        assertNull(monitor.name.value)

        // The headset connects: the device callback fires and the debounced read publishes its name.
        devices.set(
            AndroidAudioRouteMonitor.EnumeratedDevices(
                outputs = listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_WIRED_HEADSET),
                inputs = listOf(AudioDeviceInfo.TYPE_BUILTIN_MIC, AudioDeviceInfo.TYPE_WIRED_HEADSET),
                inputNames = listOf("Phone", "Pixel Buds"),
            ),
        )
        monitor.onDevicesChanged()
        advanceTimeBy(AndroidAudioRouteMonitor.DEBOUNCE_MS + 1)
        runCurrent()

        assertEquals("Pixel Buds", monitor.name.value)

        // The headset disconnects: the name goes back to none.
        devices.set(
            AndroidAudioRouteMonitor.EnumeratedDevices(
                outputs = listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER),
                inputs = listOf(AudioDeviceInfo.TYPE_BUILTIN_MIC),
                inputNames = listOf("Phone"),
            ),
        )
        monitor.onDevicesChanged()
        advanceTimeBy(AndroidAudioRouteMonitor.DEBOUNCE_MS + 1)
        runCurrent()

        assertNull(monitor.name.value)
    }
}
