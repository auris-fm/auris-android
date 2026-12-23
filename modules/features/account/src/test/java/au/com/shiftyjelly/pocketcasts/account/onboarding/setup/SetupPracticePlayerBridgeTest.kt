package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupPracticeCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The seam between step 4's practice and the player: practice commands arrive, the player is
 * driven, and each confirmation is read back from actual playback state rather than order.
 */
class SetupPracticePlayerBridgeTest {

    private class PracticePlayerSpy(
        override var isCurrentlyPlaying: Boolean = true,
        override var currentPositionSeconds: Double = 0.0,
        /** The clip's length; the player clamps a seek at its end, like MediaPlayer.seekTo. */
        private val clipEndSeconds: Double = 60.0,
    ) : SetupPracticePlayer {
        var secondsActuallySkipped: Int? = null
        var ended = 0
        override var isSeeking: Boolean = false

        override fun play() {
            isCurrentlyPlaying = true
        }
        override fun pause() {
            isCurrentlyPlaying = false
        }
        override fun skip(bySeconds: Int) {
            val moved = secondsActuallySkipped ?: bySeconds
            currentPositionSeconds = (currentPositionSeconds + moved).coerceAtMost(clipEndSeconds)
        }
        override fun end() {
            ended++
            isCurrentlyPlaying = false
        }
    }

    private fun reachesSkipCommand(player: PracticePlayerSpy): SetupPracticePlayerBridge {
        val bridge = SetupPracticePlayerBridge(player)
        val model = SetupPracticeModel(downloadReady = true)
        bridge.started()
        bridge.voiceCommand(SetupPracticeCommand.Pause, model)
        bridge.playerStateChanged(model)
        bridge.voiceCommand(SetupPracticeCommand.Play, model)
        bridge.playerStateChanged(model)
        return bridge
    }

    @Test
    fun `the pause command pauses the clip and the state confirms it`() {
        val player = PracticePlayerSpy(isCurrentlyPlaying = true, currentPositionSeconds = 8.0)
        val bridge = SetupPracticePlayerBridge(player)
        val model = SetupPracticeModel(downloadReady = true)
        bridge.started()

        bridge.voiceCommand(SetupPracticeCommand.Pause, model)
        assertFalse(player.isCurrentlyPlaying)

        bridge.playerStateChanged(model)
        assertEquals(SetupPracticeCommand.Play, model.currentCommand)
    }

    @Test
    fun `the play command resumes and the state confirms it`() {
        val player = PracticePlayerSpy(isCurrentlyPlaying = true, currentPositionSeconds = 10.0)
        val bridge = SetupPracticePlayerBridge(player)
        val model = SetupPracticeModel(downloadReady = true)
        bridge.started()
        bridge.voiceCommand(SetupPracticeCommand.Pause, model)
        bridge.playerStateChanged(model)

        bridge.voiceCommand(SetupPracticeCommand.Play, model)
        assertTrue(player.isCurrentlyPlaying)

        bridge.playerStateChanged(model)
        assertEquals(SetupPracticeCommand.SkipAhead, model.currentCommand)
    }

    @Test
    fun `a skip is confirmed by the position moving thirty seconds`() {
        val player = PracticePlayerSpy(isCurrentlyPlaying = true, currentPositionSeconds = 14.0)
        val bridge = reachesSkipCommand(player)
        val model = SetupPracticeModel(downloadReady = true)
        model.record(SetupPracticeCommand.Pause)
        model.playerDidPause()
        model.record(SetupPracticeCommand.Play)
        model.playerDidPlay()

        bridge.voiceCommand(SetupPracticeCommand.SkipAhead, model)
        assertEquals(44.0, player.currentPositionSeconds, 0.5)

        bridge.playerStateChanged(model)
        assertEquals(SetupPracticeCommand.Done, model.currentCommand)
    }

    @Test
    fun `a missed skip is not confirmed`() {
        val player = PracticePlayerSpy(isCurrentlyPlaying = true, currentPositionSeconds = 14.0)
        player.secondsActuallySkipped = 9
        val bridge = reachesSkipCommand(player)
        val model = SetupPracticeModel(downloadReady = true)
        model.record(SetupPracticeCommand.Pause)
        model.playerDidPause()
        model.record(SetupPracticeCommand.Play)
        model.playerDidPlay()

        bridge.voiceCommand(SetupPracticeCommand.SkipAhead, model)
        bridge.playerStateChanged(model)

        assertEquals(SetupPracticeCommand.SkipAhead, model.currentCommand)
    }

    @Test
    fun `a missed skip cannot be confirmed later by ordinary playback`() {
        val player = PracticePlayerSpy(isCurrentlyPlaying = true, currentPositionSeconds = 14.0)
        player.secondsActuallySkipped = 0
        val bridge = reachesSkipCommand(player)
        val model = SetupPracticeModel(downloadReady = true)
        model.record(SetupPracticeCommand.Pause)
        model.playerDidPause()
        model.record(SetupPracticeCommand.Play)
        model.playerDidPlay()

        bridge.voiceCommand(SetupPracticeCommand.SkipAhead, model)
        bridge.playerStateChanged(model)
        assertEquals(SetupPracticeCommand.SkipAhead, model.currentCommand)

        // Ordinary playback drifts past where a real jump would have put it — that is not the command.
        player.currentPositionSeconds += 30
        bridge.playerStateChanged(model)
        assertEquals(SetupPracticeCommand.SkipAhead, model.currentCommand)
    }

    @Test
    fun `saying the skip again after a failed one starts afresh`() {
        val player = PracticePlayerSpy(isCurrentlyPlaying = true, currentPositionSeconds = 14.0)
        player.secondsActuallySkipped = 0
        val bridge = reachesSkipCommand(player)
        val model = SetupPracticeModel(downloadReady = true)
        model.record(SetupPracticeCommand.Pause)
        model.playerDidPause()
        model.record(SetupPracticeCommand.Play)
        model.playerDidPlay()

        bridge.voiceCommand(SetupPracticeCommand.SkipAhead, model)
        bridge.playerStateChanged(model)

        player.secondsActuallySkipped = 30
        bridge.voiceCommand(SetupPracticeCommand.SkipAhead, model)
        bridge.playerStateChanged(model)

        assertEquals(SetupPracticeCommand.Done, model.currentCommand)
    }

    @Test
    fun `a seek still in flight does not confirm the skip until it lands`() {
        val player = PracticePlayerSpy(isCurrentlyPlaying = true, currentPositionSeconds = 14.0)
        val bridge = reachesSkipCommand(player)
        val model = SetupPracticeModel(downloadReady = true)
        model.record(SetupPracticeCommand.Pause)
        model.playerDidPause()
        model.record(SetupPracticeCommand.Play)
        model.playerDidPlay()

        // The player reports its position while the seek is still running: the seek's target,
        // not where the player landed.
        player.isSeeking = true
        bridge.voiceCommand(SetupPracticeCommand.SkipAhead, model)
        bridge.playerStateChanged(model)
        assertEquals(SetupPracticeCommand.SkipAhead, model.currentCommand)

        // The seek lands where it was sent.
        player.isSeeking = false
        bridge.playerStateChanged(model)
        assertEquals(SetupPracticeCommand.Done, model.currentCommand)
    }

    @Test
    fun `a clip that ends before the jump does is not confirmed as the thirty-second skip`() {
        // The skip rule is iOS's on both platforms: moved by thirty seconds, exact, never clamped
        // to the clip's remaining length. A clip too short for the jump lands short of it, and
        // that short move must not confirm the command — the fix is a long-enough clip.
        val player = PracticePlayerSpy(isCurrentlyPlaying = true, currentPositionSeconds = 14.0, clipEndSeconds = 29.3)
        val bridge = reachesSkipCommand(player)
        val model = SetupPracticeModel(downloadReady = true)
        model.record(SetupPracticeCommand.Pause)
        model.playerDidPause()
        model.record(SetupPracticeCommand.Play)
        model.playerDidPlay()

        bridge.voiceCommand(SetupPracticeCommand.SkipAhead, model)
        assertEquals(29.3, player.currentPositionSeconds, 0.01)
        bridge.playerStateChanged(model)

        assertEquals(SetupPracticeCommand.SkipAhead, model.currentCommand)
    }

    @Test
    fun `stopping the practice pauses the clip`() {
        val player = PracticePlayerSpy(isCurrentlyPlaying = true, currentPositionSeconds = 5.0)
        val bridge = SetupPracticePlayerBridge(player)
        bridge.started()

        bridge.stopped()

        assertFalse(player.isCurrentlyPlaying)
    }

    @Test
    fun `a pause the player reached on its own does not confirm`() {
        val player = PracticePlayerSpy(isCurrentlyPlaying = true, currentPositionSeconds = 8.0)
        val bridge = SetupPracticePlayerBridge(player)
        val model = SetupPracticeModel(downloadReady = true)
        bridge.started()

        // The player paused for its own reason (an interruption, the headset came out).
        player.pause()
        bridge.playerStateChanged(model)

        assertEquals(SetupPracticeCommand.Pause, model.currentCommand)
    }

    @Test
    fun `the practice only takes the command on screen`() {
        val player = PracticePlayerSpy()
        val bridge = SetupPracticePlayerBridge(player)
        val model = SetupPracticeModel(downloadReady = true)

        assertFalse(bridge.voiceCommand(SetupPracticeCommand.Play, model))
        assertTrue(bridge.voiceCommand(SetupPracticeCommand.Pause, model))
    }
}
