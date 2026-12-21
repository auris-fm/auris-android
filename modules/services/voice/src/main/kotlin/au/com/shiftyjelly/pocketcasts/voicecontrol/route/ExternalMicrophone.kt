package au.com.shiftyjelly.pocketcasts.voicecontrol.route

import android.media.AudioDeviceInfo

/**
 * Auto-selected external-microphone INPUT types: routed to by the platform as soon as they are
 * connected, so their presence is selection. Bluetooth is not (SCO or `setCommunicationDevice()`
 * selects those), and a bare `TYPE_USB_DEVICE` input is not either — it is decided by
 * [ExternalMicrophoneRule.isExternalMicrophone] together with the USB-output fact, which is the one place that
 * question is answered.
 */
internal fun Int.isAutoSelectedExternalMicrophone(): Boolean =
    this == AudioDeviceInfo.TYPE_WIRED_HEADSET || this == AudioDeviceInfo.TYPE_USB_HEADSET
