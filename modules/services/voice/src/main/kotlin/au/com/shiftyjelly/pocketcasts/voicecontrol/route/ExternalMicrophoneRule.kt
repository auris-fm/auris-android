package au.com.shiftyjelly.pocketcasts.voicecontrol.route

import android.media.AudioDeviceInfo

/**
 * THE ONE ROUTE DECISION (Voice Sharing, Collection; arch/android.md route table): every caller
 * that asks whether an input counts as an external microphone asks here, so listening, sharing and
 * stream confirmation cannot drift apart. The platform must POSITIVELY identify the capture input
 * as a wired, USB or Bluetooth headset, or a car kit. The built-in microphone and any input the
 * platform cannot identify are discarded. A bare `TYPE_USB_DEVICE` input is a USB-C adapter (or a
 * standalone microphone) and counts only when a USB output is present on the device; a standalone
 * USB microphone's playback is on the speaker, so it is discarded.
 */
object ExternalMicrophoneRule {

    /** True when the input device is identified as an external microphone, given the USB-output fact. */
    fun isExternalMicrophone(deviceType: Int, hasUsbOutput: Boolean): Boolean = when (deviceType) {
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        -> true
        AudioDeviceInfo.TYPE_USB_DEVICE -> hasUsbOutput
        else -> false
    }
}

/** Output types that prove a USB headset (or adapter) is plugged in and audible. */
internal fun Int.isUsbHeadsetOutput(): Boolean =
    this == AudioDeviceInfo.TYPE_USB_HEADSET || this == AudioDeviceInfo.TYPE_USB_DEVICE
