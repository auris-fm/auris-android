package au.com.shiftyjelly.pocketcasts.voicecontrol.route

import android.bluetooth.BluetoothClass
import android.media.AudioDeviceInfo

/**
 * The single route check a kept recording must pass (core PR 335 Collection): the platform must
 * POSITIVELY identify the capture input as headphones or a headset. Everything else is discarded —
 * a car kit, a speaker, and any route that cannot be identified. The rule applies to sharing only;
 * listening and voice control on other routes are unchanged.
 *
 * Android's mapping (docs/specs/arch/android.md, Voice Recording Uploads): wired and USB headsets
 * are identified by their AudioDeviceInfo type; a Bluetooth route (SCO or BLE headset) is
 * identified by the connected device's Bluetooth class, headphones or wearable headset. Hands-free
 * is discarded (it also serves car kits), and a Bluetooth route whose class cannot be read is
 * discarded rather than guessed.
 */
object RouteShareRule {

    /** True when the input device is identified as headphones or a headset for sharing. */
    fun isShareable(deviceType: Int, bluetoothDeviceClass: Int?): Boolean = when (deviceType) {
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET -> true
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET ->
            bluetoothDeviceClass == BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES ||
                bluetoothDeviceClass == BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET
        else -> false
    }
}
