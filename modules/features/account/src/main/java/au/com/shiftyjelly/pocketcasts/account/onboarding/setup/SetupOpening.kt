package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.compose.PlayerSurface
import androidx.media3.ui.compose.SURFACE_TYPE_TEXTURE_VIEW
import au.com.shiftyjelly.pocketcasts.compose.theme
import kotlinx.coroutines.delay
import au.com.shiftyjelly.pocketcasts.account.R as AccountR
import au.com.shiftyjelly.pocketcasts.localization.R as L10nR

/**
 * The opening: the bundled clip edge to edge, once, no buttons, advancing to step 1 on its own.
 * With reduce motion on, the still lockup shows for the same beat instead.
 *
 * [shouldPlayVideo] comes from [SetupOpeningModel.shouldPlayVideo]: the clip plays on a fresh
 * install, and the still lockup replaces it when the system's reduce-motion setting is on.
 */
@Composable
fun SetupOpening(
    shouldPlayVideo: Boolean,
    onEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentOnEnd by rememberUpdatedState(onEnd)
    // One end per composition: leaving the screen drops it along with the clip, so coming back
    // before the end starts clean and can still end once.
    val end = remember { SetupOpeningEnd { currentOnEnd() } }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.theme.colors.primaryUi01),
    ) {
        if (shouldPlayVideo) {
            SetupOpeningClip(
                end = end,
                modifier = Modifier.fillMaxSize(),
            )
            LaunchedEffect(Unit) {
                // The clip reaching its end is not the only way off the opening: a clip that is
                // missing, cannot start or stalls still advances after its own length plus a grace.
                delay(SetupOpeningTiming.FALLBACK_MS)
                end.deadlinePassed()
            }
        } else {
            SetupOpeningStillLockup(modifier = Modifier.fillMaxSize())
            LaunchedEffect(Unit) {
                // The still version holds for the same beat the video runs.
                delay(SetupOpeningTiming.DURATION_MS)
                end.deadlinePassed()
            }
        }
    }
}

/** The opening clip's own length and the grace a stalled clip is given before the opening ends. */
object SetupOpeningTiming {
    const val DURATION_MS = 5_500L
    const val STALL_GRACE_MS = 1_500L
    const val FALLBACK_MS = DURATION_MS + STALL_GRACE_MS
}

/**
 * Ends the opening once: the clip's end, a player error, or the fallback deadline — whichever
 * comes first. The opening has no buttons, so every way off it goes through here.
 */
internal class SetupOpeningEnd(private val onEnd: () -> Unit) {
    private var ended = false

    val isEnded: Boolean get() = ended

    /** The clip reached its end. */
    fun clipEnded() = end()

    /** The clip could not be played (missing, undecodable). */
    fun failed() = end()

    /** The clip's length plus its grace passed without the clip ending. */
    fun deadlinePassed() = end()

    private fun end() {
        if (ended) return
        ended = true
        onEnd()
    }
}

/** The reduce-motion stand-in: the mark, the name and the slogan, held for the clip's own beat. */
@Composable
private fun SetupOpeningStillLockup(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
    ) {
        Icon(
            painter = painterResource(AccountR.drawable.ic_auris_symbol_small),
            contentDescription = null,
            tint = MaterialTheme.theme.colors.primaryText01,
            modifier = Modifier.size(width = 72.dp, height = 54.dp),
        )
        Text(
            text = "Auris",
            fontSize = 34.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.theme.colors.primaryText01,
        )
        Text(
            text = stringResource(L10nR.string.onboarding_setup_slogan),
            fontSize = 17.sp,
            color = MaterialTheme.theme.colors.primaryText02,
        )
    }
}

/**
 * Plays the bundled clip, muted, once. Its end (or a playback error) ends the opening; leaving
 * composition releases the player along with its listener.
 */
// Media3's UnstableApi is lint-enforced only; here `@OptIn(UnstableApi::class)` is a fatal
// Kotlin warning under -Werror (media3-common ships the marker without the Kotlin-relevant
// metadata in this module), and marking this declaration @UnstableApi would push the marker
// out to the whole onboarding nav graph. The unstable APIs stay inside this one private
// composable, which the targeted suppression documents.
@SuppressLint("UnsafeOptInUsageError")
@Composable
private fun SetupOpeningClip(
    end: SetupOpeningEnd,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val player = remember {
        ExoPlayer.Builder(context).build().apply {
            val uri = Uri.Builder()
                .scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
                .authority(context.packageName)
                .path(AccountR.raw.onboarding_opening.toString())
                .build()
            setMediaItem(MediaItem.fromUri(uri))
            volume = 0f
            playWhenReady = true
            prepare()
        }
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) end.clipEnded()
            }

            override fun onPlayerError(error: PlaybackException) {
                end.failed()
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    PlayerSurface(
        player = player,
        // Use TextureView instead of SurfaceView to avoid rendering issues on older Android versions.
        surfaceType = SURFACE_TYPE_TEXTURE_VIEW,
        modifier = modifier,
    )
}
