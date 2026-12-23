package au.com.shiftyjelly.pocketcasts.voicecontrol.setup

import au.com.shiftyjelly.pocketcasts.preferences.voice.SetupPracticeCommand
import au.com.shiftyjelly.pocketcasts.voicecontrol.intent.VoiceIntent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The practice step's voice handoff: the three commands map, and only a handler that is installed takes them. */
class SetupPracticeHandoffTest {

    @Test
    fun `pause maps to the pause command`() {
        assertEquals(SetupPracticeCommand.Pause, SetupPracticeHandoffRelay.commandFor(VoiceIntent.Playback.Pause))
    }

    @Test
    fun `resume maps to the play command`() {
        assertEquals(SetupPracticeCommand.Play, SetupPracticeHandoffRelay.commandFor(VoiceIntent.Playback.Resume))
    }

    @Test
    fun `a forward seek of thirty seconds maps to the skip command`() {
        assertEquals(
            SetupPracticeCommand.SkipAhead,
            SetupPracticeHandoffRelay.commandFor(VoiceIntent.Playback.SeekRelative(deltaSeconds = 30, direction = "forward")),
        )
    }

    @Test
    fun `a forward skip with no amount stated is the practice's skip`() {
        assertEquals(
            SetupPracticeCommand.SkipAhead,
            SetupPracticeHandoffRelay.commandFor(VoiceIntent.Playback.SeekRelative(deltaSeconds = null, direction = "forward")),
        )
    }

    @Test
    fun `a backward skip with no amount stated is not a practice command`() {
        assertNull(SetupPracticeHandoffRelay.commandFor(VoiceIntent.Playback.SeekRelative(deltaSeconds = null, direction = "backward")))
    }

    @Test
    fun `a seek of another length or a backward seek is not a practice command`() {
        assertNull(SetupPracticeHandoffRelay.commandFor(VoiceIntent.Playback.SeekRelative(deltaSeconds = 15, direction = "forward")))
        assertNull(SetupPracticeHandoffRelay.commandFor(VoiceIntent.Playback.SeekRelative(deltaSeconds = 30, direction = "backward")))
    }

    @Test
    fun `next episode and absolute seeks are not practice commands`() {
        assertNull(SetupPracticeHandoffRelay.commandFor(VoiceIntent.Playback.NextEpisode))
        assertNull(SetupPracticeHandoffRelay.commandFor(VoiceIntent.Playback.SeekAbsolute(positionSeconds = 30)))
    }

    @Test
    fun `without an installed handler nothing is taken`() {
        val relay = SetupPracticeHandoffRelay()

        assertFalse(relay.take(SetupPracticeCommand.Pause))
    }

    @Test
    fun `an installed handler sees the command and its refusal falls through`() {
        val relay = SetupPracticeHandoffRelay()
        val seen = mutableListOf<SetupPracticeCommand>()
        relay.install { command ->
            seen += command
            command == SetupPracticeCommand.Pause
        }

        assertTrue(relay.take(SetupPracticeCommand.Pause))
        assertFalse(relay.take(SetupPracticeCommand.Play))
        assertEquals(listOf(SetupPracticeCommand.Pause, SetupPracticeCommand.Play), seen)
    }

    @Test
    fun `a cleared handler takes nothing`() {
        val relay = SetupPracticeHandoffRelay()
        relay.install { true }
        relay.clear()

        assertFalse(relay.take(SetupPracticeCommand.Pause))
    }
}
