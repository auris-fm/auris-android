package au.com.shiftyjelly.pocketcasts.compose.images

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import coil3.request.crossfade

@Composable
fun ProfileImage(
    avatarUrl: String?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    placeholder: @Composable (() -> Unit) = {},
) {
    val avatarPainter = rememberAsyncImagePainter(
        model = ImageRequest.Builder(LocalContext.current)
            .data(avatarUrl)
            .crossfade(true)
            .build(),
    )
    val state by avatarPainter.state.collectAsState()
    val isShowingPlaceholder = state !is AsyncImagePainter.State.Success

    Crossfade(
        isShowingPlaceholder,
        animationSpec = tween(500),
    ) { showPlaceholder ->
        Image(
            painter = avatarPainter,
            contentDescription = contentDescription,
            modifier = modifier
                .alpha(if (showPlaceholder) 0f else 1f),
        )

        // If the avatar image has not loaded or fails to load, show the placeholder. It is set
        // this way instead of as a placeholder on the AsyncImagePainter so the placeholder keeps
        // showing when no image exists for the account at all.
        if (showPlaceholder) {
            placeholder()
        }
    }
}
