package au.com.shiftyjelly.pocketcasts.repositories.playback

import au.com.shiftyjelly.pocketcasts.repositories.playback.LocalPlayer.Companion.VOLUME_DUCK
import au.com.shiftyjelly.pocketcasts.repositories.playback.LocalPlayer.Companion.VOLUME_NORMAL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The REAL effective-volume decision for the episode player: multiple duck causes tracked
 * independently; the player ducks while ANY cause is active and returns to full volume only when
 * the LAST one releases. This is the third-party loss during a held answer, in both orders.
 */
class EpisodeVolumeArbiterTest {

    @Test
    fun `a third party's DUCK loss during our held answer cannot lift our duck`() {
        val applied = mutableListOf<Float>()
        val arbiter = EpisodeVolumeArbiter { applied.add(it) }

        arbiter.acquire("voice_answer")
        arbiter.acquire("third_party_duck")
        arbiter.release("voice_answer")

        assertEquals(listOf(VOLUME_DUCK, VOLUME_DUCK), applied)
        assertTrue(arbiter.ducked())
    }

    @Test
    fun `our duck taken during a third party's loss outlasts the focus gain`() {
        val applied = mutableListOf<Float>()
        val arbiter = EpisodeVolumeArbiter { applied.add(it) }

        arbiter.acquire("third_party_duck")
        arbiter.acquire("voice_answer")
        // onFocusGain releases the third-party cause only
        arbiter.release("third_party_duck")

        assertEquals(listOf(VOLUME_DUCK, VOLUME_DUCK), applied)
        assertTrue(arbiter.ducked())
    }

    @Test
    fun `volume returns to normal only when the last cause releases`() {
        val applied = mutableListOf<Float>()
        val arbiter = EpisodeVolumeArbiter { applied.add(it) }

        arbiter.acquire("voice_answer")
        arbiter.acquire("third_party_duck")
        arbiter.release("third_party_duck")
        arbiter.release("voice_answer")

        assertEquals(listOf(VOLUME_DUCK, VOLUME_DUCK, VOLUME_NORMAL), applied)
        assertFalse(arbiter.ducked())
    }

    @Test
    fun `releasing a cause that is not held changes nothing`() {
        val applied = mutableListOf<Float>()
        val arbiter = EpisodeVolumeArbiter { applied.add(it) }

        assertFalse(arbiter.release("voice_answer"))
        assertEquals(emptyList<Float>(), applied)
    }
}
