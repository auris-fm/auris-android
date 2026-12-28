package au.com.shiftyjelly.pocketcasts.voicecontrol.gate.conditions

import au.com.shiftyjelly.pocketcasts.voicecontrol.gate.VoiceControlRuleState
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelDownloadState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The gate's `models_ready` rule follows the download (voice-control-core.md: voice is blocked
 * until the models are installed, and the gate is where the start is decided). The condition is
 * fed from `ModelDownloadController.state`: `Ready` allows listening, `Failed` blocks it, and
 * a download that has not finished yet is not allowed — so the gate itself starts voice when the
 * download lands, with no other writer.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ModelsReadyConditionFollowingTest {

    private fun following(state: MutableStateFlow<ModelDownloadState>) = ModelsReadyCondition.following(state, CoroutineScope(UnconfinedTestDispatcher()))

    @Test
    fun `a download in progress is not allowed`() {
        val condition = following(MutableStateFlow(ModelDownloadState.Downloading(40)))

        val state = condition.state.value
        assertTrue("a downloading model set must not allow listening", state !is VoiceControlRuleState.Allowed)
        assertEquals("models_loading", (state as VoiceControlRuleState.Unknown).reason)
    }

    @Test
    fun `a download that has not started is not allowed`() {
        val condition = following(MutableStateFlow(ModelDownloadState.NotStarted))

        val state = condition.state.value
        assertTrue(state is VoiceControlRuleState.Unknown)
        assertEquals("models_not_downloaded", (state as VoiceControlRuleState.Unknown).reason)
    }

    @Test
    fun `a failed download blocks`() {
        val condition = following(MutableStateFlow(ModelDownloadState.Failed("network")))

        val state = condition.state.value
        assertTrue(state is VoiceControlRuleState.Blocked)
        assertEquals("model_download_failed", (state as VoiceControlRuleState.Blocked).reason)
    }

    @Test
    fun `free space needed is not allowed`() {
        val condition = following(MutableStateFlow(ModelDownloadState.NeedsFreeSpace(1_000)))

        val state = condition.state.value
        assertTrue(state is VoiceControlRuleState.Unknown)
        assertEquals("models_not_downloaded", (state as VoiceControlRuleState.Unknown).reason)
    }

    @Test
    fun `a download that has not started reads not allowed at construction`() {
        // The first read happens before any emission is collected: the initial value must not
        // be the permissive default, or a gate read at process start would admit a start.
        val condition = ModelsReadyCondition.following(
            MutableStateFlow(ModelDownloadState.NotStarted),
            CoroutineScope(UnconfinedTestDispatcher()),
        )

        assertTrue(condition.state.value !is VoiceControlRuleState.Allowed)
    }

    @Test
    fun `the download landing allows listening`() {
        val state = MutableStateFlow<ModelDownloadState>(ModelDownloadState.Downloading(40))
        val condition = following(state)
        assertTrue(condition.state.value !is VoiceControlRuleState.Allowed)

        state.value = ModelDownloadState.Ready

        assertEquals(VoiceControlRuleState.Allowed, condition.state.value)
    }

    @Test
    fun `a download that fails after being ready blocks again`() {
        val state = MutableStateFlow<ModelDownloadState>(ModelDownloadState.Ready)
        val condition = following(state)
        assertEquals(VoiceControlRuleState.Allowed, condition.state.value)

        state.value = ModelDownloadState.Failed("checksum")

        val blocked = condition.state.value
        assertTrue(blocked is VoiceControlRuleState.Blocked)
        assertEquals("model_download_failed", (blocked as VoiceControlRuleState.Blocked).reason)
    }
}
