package au.com.shiftyjelly.pocketcasts.voicecontrol.route

import android.media.AudioDeviceInfo

/**
 * The single route check a kept recording must pass (Voice Sharing, Collection): the platform must
 * POSITIVELY identify the capture input as an external wired or Bluetooth microphone — headphones,
 * a headset, a USB headset or a car. The built-in microphone and any input the platform cannot
 * identify are discarded. The rule applies to sharing only; listening and voice control on other
 * routes are unchanged.
 *
 * Android's mapping (docs/specs/arch/android.md, Voice Recording Uploads): wired headsets and
 * every Bluetooth input by their AudioDeviceInfo type, whatever the Bluetooth device is. No extra
 * permission is needed for these types. USB is treated like any other discarded input: the
 * listening gate never starts capture on a USB route, so a USB keep rule could never apply.
 */
object RouteShareRule {

    /** True when the input device is identified as an external microphone for sharing. */
    fun isShareable(deviceType: Int): Boolean = when (deviceType) {
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        -> true
        else -> false
    }
}
