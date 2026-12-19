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
class RouteShareRuleTest {

    @Test
    fun `wired headsets are shareable by type`() {
        assertTrue(RouteShareRule.isShareable(AudioDeviceInfo.TYPE_WIRED_HEADSET))
    }

    @Test
    fun `USB inputs are discarded - the listening gate never starts capture on a USB route`() {
        assertFalse(RouteShareRule.isShareable(AudioDeviceInfo.TYPE_USB_DEVICE))
        assertFalse(RouteShareRule.isShareable(AudioDeviceInfo.TYPE_USB_HEADSET))
    }

    @Test
    fun `every bluetooth input is shareable - headphones, hands-free or a car`() {
        assertTrue(RouteShareRule.isShareable(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertTrue(RouteShareRule.isShareable(AudioDeviceInfo.TYPE_BLE_HEADSET))
    }

    @Test
    fun `a bluetooth output-only route is not an input and is discarded`() {
        assertFalse(RouteShareRule.isShareable(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
    }

    @Test
    fun `the builtin microphone and unknown inputs are discarded`() {
        assertFalse(RouteShareRule.isShareable(AudioDeviceInfo.TYPE_BUILTIN_MIC))
        assertFalse(RouteShareRule.isShareable(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        assertFalse(RouteShareRule.isShareable(-1))
    }
}
