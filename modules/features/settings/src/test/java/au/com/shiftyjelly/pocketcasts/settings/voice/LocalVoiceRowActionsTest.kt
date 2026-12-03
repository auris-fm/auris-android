package au.com.shiftyjelly.pocketcasts.settings.voice

import au.com.shiftyjelly.pocketcasts.voicecontrol.tts.TtsModelState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Settings page's local-voice rows follow ONE rule (spec): the state
 * derives from the verified files on disk; Ready means the full verified set,
 * anything less offers Download (which resumes). Delete is not sticky.
 */
class LocalVoiceRowActionsTest {

    @Test
    fun `an absent model offers download and no delete`() {
        val rows = localVoiceRowActionsFor(TtsModelState.Absent)
        assertTrue("a deleted or never-installed model must offer Download", rows.showDownload)
        assertFalse("nothing verified on disk means nothing to delete", rows.showDelete)
    }

    @Test
    fun `a failed download offers download`() {
        val rows = localVoiceRowActionsFor(TtsModelState.Failed("boom"))
        assertTrue(rows.showDownload)
        assertFalse(rows.showDelete)
    }

    @Test
    fun `ready and loaded states offer delete without download`() {
        for (state in listOf(TtsModelState.Released, TtsModelState.Loaded as TtsModelState)) {
            val rows = localVoiceRowActionsFor(state)
            assertTrue("$state is verified on disk: delete offered", rows.showDelete)
            assertFalse("$state needs no download row", rows.showDownload)
        }
    }

    @Test
    fun `in-flight states render progress rows only`() {
        assertEquals(LocalVoiceRowActions(showDownload = false, showDelete = false), localVoiceRowActionsFor(TtsModelState.Downloading(40)))
        assertEquals(LocalVoiceRowActions(showDownload = false, showDelete = false), localVoiceRowActionsFor(TtsModelState.Loading))
    }
}
