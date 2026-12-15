package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The in-app "Getting voice ready · N%" line (spec onboarding.md, model
 * download, progress): after the intro, a small line sits in the app until the
 * models are ready. While the intro runs, nothing about the download is shown.
 */
class GettingReadyLineTest {

    private fun ui(state: ModelDownloadState, onboardingDone: Boolean = true, supported: Boolean = true) =
        GettingReadyLine.update(state, onboardingDone, supported)

    @Test
    fun `a downloading state shows the line with its percent`() {
        val ui = ui(ModelDownloadState.Downloading(progressPercent = 62))
        assertTrue(ui.visible)
        assertEquals(62, ui.progressPercent)
    }

    @Test
    fun `a ready state hides the line`() {
        assertFalse(ui(ModelDownloadState.Ready).visible)
    }

    @Test
    fun `not started hides the line`() {
        assertFalse(ui(ModelDownloadState.NotStarted).visible)
    }

    @Test
    fun `a failure hides the line - settings owns the error`() {
        assertFalse(ui(ModelDownloadState.Failed(reason = "x")).visible)
    }

    @Test
    fun `the free-space refusal hides the line`() {
        assertFalse(ui(ModelDownloadState.NeedsFreeSpace(requiredBytes = 1)).visible)
    }

    @Test
    fun `while the intro runs nothing about the download is shown`() {
        assertFalse(
            ui(
                ModelDownloadState.Downloading(progressPercent = 10),
                onboardingDone = false,
            ).visible,
        )
    }

    @Test
    fun `an unsupported language never shows the line`() {
        assertFalse(
            ui(
                ModelDownloadState.Downloading(progressPercent = 10),
                supported = false,
            ).visible,
        )
    }
}
