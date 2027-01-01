package au.com.shiftyjelly.pocketcasts.settings

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalDensity
import androidx.fragment.app.viewModels
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import au.com.shiftyjelly.pocketcasts.compose.AppThemeWithBackground
import au.com.shiftyjelly.pocketcasts.compose.extensions.contentWithoutConsumedInsets
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import au.com.shiftyjelly.pocketcasts.settings.viewmodel.FeedbackViewModel
import au.com.shiftyjelly.pocketcasts.ui.extensions.setupKeyboardModePan
import au.com.shiftyjelly.pocketcasts.ui.extensions.setupKeyboardModeResize
import au.com.shiftyjelly.pocketcasts.views.fragments.BaseFragment
import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions.MicYieldRequest
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import au.com.shiftyjelly.pocketcasts.localization.R as LR

/** Settings → Help & feedback: the app's own feedback form, replacing the Pocket Casts help page. */
@AndroidEntryPoint
class FeedbackFragment : BaseFragment() {
    @Inject
    lateinit var settings: Settings

    @Inject
    lateinit var micYieldRequest: MicYieldRequest

    private val viewModel: FeedbackViewModel by viewModels()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ) = contentWithoutConsumedInsets {
        AppThemeWithBackground(theme.activeTheme) {
            val state by viewModel.state.collectAsStateWithLifecycle()
            val bottomInsetPx by settings.bottomInset.collectAsStateWithLifecycle(0)

            FeedbackPage(
                state = state,
                onMessageChange = viewModel::onMessageChange,
                onSend = viewModel::send,
                onGoBack = {
                    activity?.onBackPressedDispatcher?.onBackPressed()
                },
                onAccept = {
                    Toast.makeText(requireContext(), LR.string.feedback_form_sent, Toast.LENGTH_SHORT).show()
                    activity?.onBackPressedDispatcher?.onBackPressed()
                },
                bottomInset = with(LocalDensity.current) { bottomInsetPx.toDp() },
            )
        }
    }

    @SuppressLint("MissingSuperCall") // False positive
    override fun onAttach(context: Context) {
        super.onAttach(context)
        setupKeyboardModeResize()
    }

    override fun onDetach() {
        super.onDetach()
        setupKeyboardModePan()
    }

    /**
     * Help & feedback needs the microphone itself — the keyboard's voice input. While the page
     * is open the voice gate yields the mic (the release/reacquire path an incoming call or
     * another app's audio already uses); leaving the page gives it back.
     */
    override fun onResume() {
        super.onResume()
        micYieldRequest.setOpen(true)
    }

    override fun onPause() {
        super.onPause()
        micYieldRequest.setOpen(false)
    }
}
