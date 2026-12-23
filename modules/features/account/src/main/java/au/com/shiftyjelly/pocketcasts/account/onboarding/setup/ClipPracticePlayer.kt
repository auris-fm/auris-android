package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import android.content.Context
import android.media.MediaPlayer
import au.com.shiftyjelly.pocketcasts.account.R as AccountR

/**
 * Step 4's own player: the bundled practice clip, played directly, never through the app's
 * PlaybackManager. Nothing here touches the playback queue or the person's episode.
 */
class ClipPracticePlayer(context: Context) : SetupPracticePlayer {

    private var clip: MediaPlayer? = MediaPlayer.create(context.applicationContext, AccountR.raw.onboarding_practice)
    private var seeking = false

    override val isCurrentlyPlaying: Boolean
        get() = clip?.isPlaying == true

    override val currentPositionSeconds: Double
        get() = (clip?.currentPosition ?: 0) / 1000.0

    override val isSeeking: Boolean
        get() = seeking

    override fun play() {
        clip?.start()
    }

    override fun pause() {
        clip?.pause()
    }

    override fun skip(bySeconds: Int) {
        val player = clip ?: return
        val target = (player.currentPosition + bySeconds * 1000).coerceAtLeast(0)
        seeking = true
        player.seekTo(target)
    }

    override fun end() {
        seeking = false
        clip?.let {
            it.release()
            clip = null
        }
    }
}
