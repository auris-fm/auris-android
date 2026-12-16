package au.com.shiftyjelly.pocketcasts.voicecontrol.route

import android.bluetooth.BluetoothClass
import android.media.AudioDeviceInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The sharing route rule is a POSITIVE identification (core PR 335): a recording is kept only
 * from an input the platform identifies as headphones or a headset — wired or USB headsets by
 * type, Bluetooth by device class. Everything else is discarded, including hands-free (many car
 * kits), car audio, an unreadable class and the built-in microphone. The mapping below is the
 * platform's own constants, never hand-built values.
 */
class RouteShareRuleTest {

    @Test
    fun `wired and USB headsets are shareable by type alone`() {
        assertTrue(RouteShareRule.isShareable(AudioDeviceInfo.TYPE_WIRED_HEADSET, null))
        assertTrue(RouteShareRule.isShareable(AudioDeviceInfo.TYPE_USB_HEADSET, null))
    }

    @Test
    fun `every bluetooth input is discarded - the app declares and requests no bluetooth permission`() {
        // Ruled on #core:#161 (spec PR 335 at 68088966/78…): without BLUETOOTH_CONNECT the
        // headphones-vs-hands-free class is unreadable, so no Bluetooth route is shareable and a
        // future one needs a deliberate permission PR.
        assertFalse(RouteShareRule.isShareable(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, null))
        assertFalse(RouteShareRule.isShareable(AudioDeviceInfo.TYPE_BLE_HEADSET, null))
        // Even a hypothetically known class changes nothing while the route type itself is out.
        assertFalse(RouteShareRule.isShareable(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES))
        assertFalse(RouteShareRule.isShareable(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET))
        assertFalse(RouteShareRule.isShareable(AudioDeviceInfo.TYPE_BLE_HEADSET, BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES))
        assertFalse(RouteShareRule.isShareable(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE))
        assertFalse(RouteShareRule.isShareable(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, null))
    }

    @Test
    fun `hands-free profile inputs are discarded`() {
        // Hands-free profile serves many headsets but also many car kits; the spec discards it.
        assertFalse(RouteShareRule.isShareable(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE))
    }

    @Test
    fun `everything else - speakers, builtin mic, unknown - is discarded`() {
        assertFalse(RouteShareRule.isShareable(AudioDeviceInfo.TYPE_BUILTIN_MIC, null))
        assertFalse(RouteShareRule.isShareable(AudioDeviceInfo.TYPE_BUILTIN_MIC, BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES))
        assertFalse(RouteShareRule.isShareable(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, null))
        assertFalse(RouteShareRule.isShareable(-1, null))
    }
}
