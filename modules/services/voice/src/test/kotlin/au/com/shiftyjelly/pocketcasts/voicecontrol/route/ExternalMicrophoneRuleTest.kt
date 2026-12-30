package au.com.shiftyjelly.pocketcasts.voicecontrol.route

import android.media.AudioDeviceInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The sharing route rule is a POSITIVE identification (Voice Sharing, Collection): a recording is
 * kept only from an input the platform identifies as an external wired or Bluetooth microphone —
 * headphones, a headset, a USB headset or a car. The built-in microphone and any input the platform
 * cannot identify are discarded. The mapping below is the platform's own constants, never
 * hand-built values.
 */
class ExternalMicrophoneRuleTest {

    @Test
    fun `wired headsets are shareable by type`() {
        assertTrue(ExternalMicrophoneRule.isExternalMicrophone(AudioDeviceInfo.TYPE_WIRED_HEADSET, hasUsbOutput = false))
    }

    @Test
    fun `a USB headset is shareable by type`() {
        assertTrue(ExternalMicrophoneRule.isExternalMicrophone(AudioDeviceInfo.TYPE_USB_HEADSET, hasUsbOutput = false))
    }

    @Test
    fun `a USB adapter input is shareable only with a USB output on the device`() {
        assertTrue(
            "USB-C to 3.5 mm adapter with a headset mic: USB output on the same device",
            ExternalMicrophoneRule.isExternalMicrophone(AudioDeviceInfo.TYPE_USB_DEVICE, hasUsbOutput = true),
        )
        assertFalse(
            "a standalone USB microphone's playback is on the speaker",
            ExternalMicrophoneRule.isExternalMicrophone(AudioDeviceInfo.TYPE_USB_DEVICE, hasUsbOutput = false),
        )
    }

    @Test
    fun `every bluetooth input is shareable - headphones, hands-free or a car`() {
        assertTrue(ExternalMicrophoneRule.isExternalMicrophone(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, hasUsbOutput = false))
        assertTrue(ExternalMicrophoneRule.isExternalMicrophone(AudioDeviceInfo.TYPE_BLE_HEADSET, hasUsbOutput = false))
    }

    @Test
    fun `a bluetooth output-only route is not an input and is discarded`() {
        assertFalse(ExternalMicrophoneRule.isExternalMicrophone(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, hasUsbOutput = false))
    }

    @Test
    fun `the builtin microphone and unknown inputs are discarded`() {
        assertFalse(ExternalMicrophoneRule.isExternalMicrophone(AudioDeviceInfo.TYPE_BUILTIN_MIC, hasUsbOutput = false))
        assertFalse(ExternalMicrophoneRule.isExternalMicrophone(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, hasUsbOutput = false))
        assertFalse(ExternalMicrophoneRule.isExternalMicrophone(-1, hasUsbOutput = false))
    }
}
