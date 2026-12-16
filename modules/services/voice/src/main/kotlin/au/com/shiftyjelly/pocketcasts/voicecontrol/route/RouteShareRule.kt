package au.com.shiftyjelly.pocketcasts.voicecontrol.route

import android.media.AudioDeviceInfo

/**
 * The single route check a kept recording must pass (core PR 335 Collection): the platform must
 * POSITIVELY identify the capture input as headphones or a headset. Everything else is discarded —
 * a car kit, a speaker, and any route that cannot be identified. The rule applies to sharing only;
 * listening and voice control on other routes are unchanged.
 *
 * Android's mapping (docs/specs/arch/android.md, Voice Recording Uploads, as ruled on #core:#161):
 * wired and USB headsets are identified by their AudioDeviceInfo type. Every Bluetooth input is
 * discarded — the app declares and requests no Bluetooth permission, so the class that would
 * distinguish headphones from hands-free is unreadable; enabling Bluetooth sharing needs a
 * deliberate permission PR.
 */
object RouteShareRule {

    /**
     * True when the input device is identified as headphones or a headset for sharing. The
     * [bluetoothDeviceClass] parameter is kept for a future permission PR; today no Bluetooth
     * input is shareable, so it is deliberately ignored.
     */
    fun isShareable(deviceType: Int, @Suppress("UNUSED_PARAMETER") bluetoothDeviceClass: Int?): Boolean = when (deviceType) {
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET -> true
        else -> false
    }
}
