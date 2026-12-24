package au.com.shiftyjelly.pocketcasts.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.ui.platform.ComposeView
import au.com.shiftyjelly.pocketcasts.compose.AppThemeWithBackground
import au.com.shiftyjelly.pocketcasts.settings.voice.GuidedTryPage
import au.com.shiftyjelly.pocketcasts.ui.theme.Theme
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * "Into the app" (onboarding.md): the guided first try is offered here when
 * a playback start qualifies — the player is open, at least a minute
 * remains, and the models are ready — full screen, dismissible, once. This
 * activity is that sheet's only surface: playback start is the only way in.
 */
@AndroidEntryPoint
class GuidedTryActivity : AppCompatActivity() {

    @Inject
    lateinit var theme: Theme

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(
            ComposeView(this).apply {
                setContent {
                    AppThemeWithBackground(theme.activeTheme) {
                        GuidedTryPage(onDone = { finishAsTaskRootIfNeeded() })
                    }
                }
            },
        )
    }

    internal fun finishAsTaskRootIfNeeded() = this.finishGuidedTryAsTaskRootIfNeeded()
}

/** Finishing the try lands the user in the app: when the try is the task's
 *  root (the notification started it while the process was dead) MainActivity
 *  is started first; otherwise the activity beneath (the page the user was on)
 *  is revealed as-is. */
internal fun Activity.finishGuidedTryAsTaskRootIfNeeded() {
    val root = isTaskRoot
    finish()
    if (root) {
        startActivity(Intent(this, MainActivity::class.java))
    }
}
