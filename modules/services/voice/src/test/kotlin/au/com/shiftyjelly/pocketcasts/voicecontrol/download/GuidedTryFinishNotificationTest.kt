package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The guided try's background-finish notification (spec onboarding.md, guided
 * first try): if the models finish while the app is in the background, a
 * notification offers the same try — but only when notification permission is
 * already granted, the intro is finished, and the microphone is granted, and
 * only once. This flow adds no notification prompt of its own; without the
 * permission the try is offered the next time the app opens.
 */
class GuidedTryFinishNotificationTest {

    private fun notify(
        inForeground: Boolean = false,
        introFinished: Boolean = true,
        micGranted: Boolean = true,
        notificationPermission: Boolean = true,
        notifiedBefore: Boolean = false,
        languageSupported: Boolean = true,
    ) = GuidedTryFinishNotification.shouldNotify(
        inForeground = inForeground,
        introFinished = introFinished,
        micGranted = micGranted,
        notificationPermission = notificationPermission,
        notifiedBefore = notifiedBefore,
        languageSupported = languageSupported,
    )

    @Test
    fun `models finishing in the background notify`() {
        assertTrue(notify())
    }

    @Test
    fun `models finishing in the foreground do not notify - the app offers in place`() {
        assertFalse(notify(inForeground = true))
    }

    @Test
    fun `without notification permission it is offered on the next open instead`() {
        assertFalse(notify(notificationPermission = false))
    }

    @Test
    fun `without the microphone it is never offered`() {
        assertFalse(notify(micGranted = false))
    }

    @Test
    fun `a still-running intro offers at step 7, not by notification`() {
        assertFalse(notify(introFinished = false))
    }

    @Test
    fun `the notification posts only once`() {
        assertFalse(notify(notifiedBefore = true))
    }

    @Test
    fun `an unsupported language never notifies`() {
        assertFalse(notify(languageSupported = false))
    }
}
