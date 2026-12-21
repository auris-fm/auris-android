package au.com.shiftyjelly.pocketcasts.voicecontrol.route

import android.media.AudioDeviceInfo

/**
 * Audio input types that count as an external microphone.
 *
 * [isAutoSelectedExternalMicrophone] types are routed to by the platform as soon as they are
 * connected, so their presence is selection. Bluetooth is not: a classic headset needs SCO and LE
 * Audio needs `setCommunicationDevice()`, so those are never auto-selected.
 *
 * One place defines the set so the route classifier and the capture-start confirmation cannot
 * disagree about the same device — a device classified as an external microphone but refused at
 * confirmation would leave capture permanently off.
 *
 * A USB headset is auto-selected like a wired one. A bare `TYPE_USB_DEVICE` input is NOT: it is a
 * USB-C to 3.5 mm adapter (or a standalone microphone), and it counts only with a USB output on
 * the same device — the caller that has the output types in hand decides, so a standalone USB
 * microphone with playback on the speaker stays `Exposed` and blocked.
 */
internal fun Int.isAutoSelectedExternalMicrophone(): Boolean =
    this == AudioDeviceInfo.TYPE_WIRED_HEADSET || this == AudioDeviceInfo.TYPE_USB_HEADSET

internal fun Int.isUsbAdapterInput(): Boolean = this == AudioDeviceInfo.TYPE_USB_DEVICE

/** Output types that prove a USB headset (or adapter) is plugged in and audible. */
internal fun Int.isUsbHeadsetOutput(): Boolean =
    this == AudioDeviceInfo.TYPE_USB_HEADSET || this == AudioDeviceInfo.TYPE_USB_DEVICE

/** Types a selected input may have for capture: the auto-selected ones plus Bluetooth and USB. */
internal fun Int.isExternalMicrophone(): Boolean = isAutoSelectedExternalMicrophone() ||
    this == AudioDeviceInfo.TYPE_BLE_HEADSET ||
    this == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
    this == AudioDeviceInfo.TYPE_USB_DEVICE
