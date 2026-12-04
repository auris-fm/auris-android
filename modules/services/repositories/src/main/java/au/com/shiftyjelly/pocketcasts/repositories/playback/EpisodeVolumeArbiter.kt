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
 * [apply] is the player's volume write. It runs on the caller's thread, like every other
 * `setVolume` call site today; the causes set is concurrent-safe, and per-cause acquire/release
 * are expected to be serialized by the caller that owns that cause.
 */
class EpisodeVolumeArbiter(private val apply: (Float) -> Unit) {

    private val causes: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Claim a duck cause; the first active cause ducks the player. Returns TRUE if newly added. */
    fun acquire(cause: String): Boolean {
        val added = causes.add(cause)
        if (added) apply(VOLUME_DUCK)
        return added
    }

    /** Drop a duck cause; the player returns to full volume only when the LAST cause releases. */
    fun release(cause: String): Boolean {
        val removed = causes.remove(cause)
        if (removed && causes.isEmpty()) apply(VOLUME_NORMAL)
        return removed
    }

    /** TRUE while any cause holds the player's volume down. */
    fun ducked(): Boolean = causes.isNotEmpty()
}
