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

    /** Which seek owns the in-flight flag; an earlier completion cannot clear a later seek's. */
    private val seek = SeekOwnership()

    override val isCurrentlyPlaying: Boolean
        get() = clip?.isPlaying == true

    override val currentPositionSeconds: Double
        get() = (clip?.currentPosition ?: 0) / 1000.0

    override val durationSeconds: Double
        get() = (clip?.duration ?: 0) / 1000.0

    override val isSeeking: Boolean
        get() = seek.isSeeking

    override fun play() {
        clip?.start()
    }

    override fun pause() {
        clip?.pause()
    }

    /**
     * A jump ahead lands where the clip actually lands; practice reads the position back rather
     * than assuming the seek hit the second asked for. The latest seek owns the in-flight flag
     * however its seek ended — the step reads the position after that, so a seek that did not land
     * cannot confirm a jump.
     */
    override fun skip(bySeconds: Int) {
        val player = clip ?: return
        val target = (player.currentPosition + bySeconds * 1000).coerceAtLeast(0)
        val token = seek.begin()
        player.setOnSeekCompleteListener { completed ->
            if (token == seek.latestToken) seek.complete(token)
        }
        player.seekTo(target)
    }

    override fun end() {
        seek.reset()
        clip?.let {
            it.setOnSeekCompleteListener(null)
            it.release()
            clip = null
        }
    }
}
