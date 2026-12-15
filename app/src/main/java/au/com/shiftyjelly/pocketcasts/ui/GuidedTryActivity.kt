package au.com.shiftyjelly.pocketcasts.ui

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.ui.platform.ComposeView
import au.com.shiftyjelly.pocketcasts.compose.AppThemeWithBackground
import au.com.shiftyjelly.pocketcasts.settings.voice.GuidedTryPage
import au.com.shiftyjelly.pocketcasts.ui.theme.Theme
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * Onboarding step 7 ("Into the app", onboarding.md): when the models are
 * already ready as the user lands in the app after the intro, the guided
 * first try is offered here — full screen, dismissible, once.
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
                        GuidedTryPage(onDone = { finish() })
                    }
                }
            },
        )
    }
}
