package au.com.shiftyjelly.pocketcasts.voicecontrol.intent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LfmPromptTest {
    @Test
    fun systemPrompt_isExactShortLine() {
        assertEquals(
            "You map podcast voice commands to a tool call.",
            LfmPrompt.SYSTEM,
        )
    }

    @Test
    fun request_doesNotDumpTools() {
        val text = LfmPrompt.render(transcript = "pause")
        assertFalse(text.contains("List of tools"))
        assertTrue(text.contains("<|im_start|>system\nYou map podcast voice commands to a tool call."))
        assertTrue(text.endsWith("<|im_start|>assistant\n"))
    }

}
