package au.com.shiftyjelly.pocketcasts.repositories.playback

import java.util.concurrent.ConcurrentHashMap
import au.com.shiftyjelly.pocketcasts.repositories.playback.LocalPlayer.Companion.VOLUME_DUCK
import au.com.shiftyjelly.pocketcasts.repositories.playback.LocalPlayer.Companion.VOLUME_NORMAL

/**
 * ONE effective-volume decision for the episode player, from a SET of concurrent causes: the
 * voice answer's own duck, a third party's duckable focus loss, and any future cause. Each cause
 * is acquired and released independently; the player's volume is ducked while ANY cause is
 * active and returns to normal only when the LAST one releases. This is what keeps our answer's
 * duck from clobbering a third party's DUCK loss, and a focus GAIN from lifting our answer's
 * duck while it is still held.
 *
 * [apply] is the player's volume write. Callers route acquire/release onto the player's owning
 * (main/application) thread — [PlaybackManager] does this for the voice-answer cause — so
 * `setVolume` never runs off the player's thread, and the lock above only orders concurrent
 * arrivals.
 */
class EpisodeVolumeArbiter(private val apply: (Float) -> Unit) {

    // ONE lock around set-update AND apply: a cause release computes "was that the last cause"
    // and writes the volume inside the same critical section, so a concurrent acquire's DUCK
    // write can never be overtaken by an already-decided NORMAL write.
    private val lock = Any()
    private val causes = HashSet<String>()

    /** Claim a duck cause; the first active cause ducks the player. Returns TRUE if newly added. */
    fun acquire(cause: String): Boolean = synchronized(lock) {
        val added = causes.add(cause)
        if (added) apply(VOLUME_DUCK)
        added
    }

    /** Drop a duck cause; the player returns to full volume only when the LAST cause releases. */
    fun release(cause: String): Boolean = synchronized(lock) {
        val removed = causes.remove(cause)
        if (removed && causes.isEmpty()) apply(VOLUME_NORMAL)
        removed
    }

    /**
     * Re-apply the CURRENT effective volume. A local player resets its own volume to NORMAL when
     * it (re)starts ([LocalPlayer.playIfAllowed]); the manager calls this on the player's thread
     * right after a player-playing event so the (re)start lands at the arbiter's volume instead:
     * ducked while a cause (our answer's included) is still held, NORMAL only when none is.
     */
    fun applyCurrent(): Unit = synchronized(lock) {
        apply(if (causes.isEmpty()) VOLUME_NORMAL else VOLUME_DUCK)
    }

    /** TRUE while any cause holds the player's volume down. */
    fun ducked(): Boolean = synchronized(lock) { causes.isNotEmpty() }
}
