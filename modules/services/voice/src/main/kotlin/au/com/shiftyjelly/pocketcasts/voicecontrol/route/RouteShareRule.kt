package au.com.shiftyjelly.pocketcasts.voicecontrol.route

import android.media.AudioDeviceInfo

/**
 * The single route check a kept recording must pass (Voice Sharing, Collection): the platform must
 * POSITIVELY identify the capture input as an external microphone — a wired, USB or Bluetooth
 * headset, or a car kit. The built-in microphone and any input the platform cannot identify are
 * discarded. The rule applies to sharing only; listening and voice control on other routes are
 * unchanged.
 *
 * Android's mapping (docs/specs/arch/android.md, Voice Recording Uploads) is the route table's
 * `Headset(hasMicrophone = true)` set: wired and USB headsets and every Bluetooth input by their
 * `AudioDeviceInfo` type, whatever the Bluetooth device is. A bare `TYPE_USB_DEVICE` input is a
 * USB-C adapter (or a standalone microphone) and counts only with a USB output on the same
 * device; a standalone USB microphone's playback is on the speaker, so it is discarded. No extra
 * permission is needed for any of these types.
 */
object RouteShareRule {

    /** True when the input device is identified as an external microphone for sharing. */
    fun isShareable(deviceType: Int, outputDeviceTypes: List<Int> = emptyList()): Boolean = when (deviceType) {
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        -> true
        AudioDeviceInfo.TYPE_USB_DEVICE -> outputDeviceTypes.any { it.isUsbHeadsetOutput() }
        else -> false
    }
}
