package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The gate the listening service consults instead of downloading (Onboarding: the download
 * leaves VoiceControlService — the service never starts one). It maps the download state to
 * a listening decision: admit only the VERIFIED-READY state; every other state blocks with
 * the reason Settings shows.
 */
class ModelReadinessGateTest {

    @Test
    fun `listening is admitted only after verification reports ready`() {
        assertEquals(ModelReadinessGate.Decision.Admit, ModelReadinessGate.decide(ModelDownloadState.Ready))
    }

    @Test
    fun `a download in progress blocks listening`() {
        val d = ModelReadinessGate.decide(ModelDownloadState.Downloading(progressPercent = 40))
        assertEquals(ModelReadinessGate.Decision.Block("models are downloading (40%)"), d)
    }

    @Test
    fun `the free-space refusal blocks listening`() {
        val d = ModelReadinessGate.decide(ModelDownloadState.NeedsFreeSpace(requiredBytes = 100))
        val block = d as ModelReadinessGate.Decision.Block
        assertEquals("Needs 100 B free space", block.reason)
    }

    @Test
    fun `a failed download blocks listening with the error`() {
        val d = ModelReadinessGate.decide(ModelDownloadState.Failed(reason = "HTTP 500"))
        val block = d as ModelReadinessGate.Decision.Block
        assertEquals("Model download failed: HTTP 500", block.reason)
    }

    @Test
    fun `an unsupported language (not started) blocks listening`() {
        val d = ModelReadinessGate.decide(ModelDownloadState.NotStarted)
        assertEquals(ModelReadinessGate.Decision.Block("no model download has started"), d)
    }
}
