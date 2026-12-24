package au.com.shiftyjelly.pocketcasts.voicecontrol.route

import android.media.AudioDeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RoutedOutputPublicationAdapterTest {

    @Test
    fun `pausing and resuming republishes`() {
        val observer = RoutedOutputObserver()
        val adapter = RoutedOutputPublicationAdapter(observer)

        adapter.publish(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        assertEquals(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, observer.current())

        // Pause: publish(null) withdraws the value without spending the claim.
        adapter.publish(null)
        assertNull("a pause must clear the slot", observer.current())

        // Resume: the next playback must publish again.
        adapter.publish(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        assertEquals(
            "a later playback must still be able to publish after a pause",
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            observer.current(),
        )
    }

    @Test
    fun `a superseded stream publishing null leaves the other stream's value`() {
        val observer = RoutedOutputObserver()
        val adapter = RoutedOutputPublicationAdapter(observer)
        adapter.publish(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)

        // Another stream takes the slot and publishes its own route.
        val other = observer.observe()
        other.publishType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)

        // The main player pauses: its claim is stale, so its clear must not touch the
        // other stream's value.
        adapter.publish(null)
        assertEquals(
            "a superseded stream's null must not clear the replacement's value",
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            observer.current(),
        )
    }

    @Test
    fun `a superseded claim re-observes on the next publish`() {
        val observer = RoutedOutputObserver()
        val adapter = RoutedOutputPublicationAdapter(observer)
        adapter.publish(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)

        // Another stream (e.g. CloudAudioPlayer's per-answer observe) takes the slot.
        val other = observer.observe()
        other.publishType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)

        // The main player publishes again: it must take a fresh claim rather than vanish.
        adapter.publish(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        assertEquals(
            "a publish after supersession must re-claim the slot",
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            observer.current(),
        )
    }
}
