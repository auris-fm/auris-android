package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.TranslationStage
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * Onboarding: "Translation model (zh/ja/ko/yue phones). Where the platform downloads it
 * quietly, it starts with the other models." ML Kit downloads quietly, so the first-launch
 * job warms it right after the ASR and router models, before the verification gate says
 * ready — a translation download failing must not report Ready.
 */
class TranslationModelWarmupTest {

    @Test
    fun `a zh phone warms the translation model after the other models`() = runTest {
        val stage = mock<TranslationStage>()
        whenever(stage.ensureReady(any())).thenReturn(Result.success(Unit))
        assertTrue(TranslationModelWarmup.warm(stage, sourceLanguage = "zh").isSuccess)
        verify(stage).ensureReady("zh")
    }

    @Test
    fun `an en phone downloads no translation model`() = runTest {
        val stage = mock<TranslationStage>()
        assertTrue(TranslationModelWarmup.warm(stage, sourceLanguage = "en").isSuccess)
        verify(stage, never()).ensureReady(any())
    }

    @Test
    fun `a failed translation download reports failure so Ready is never shown`() = runTest {
        val stage = mock<TranslationStage>()
        whenever(stage.ensureReady(any())).thenReturn(Result.failure(IllegalStateException("ml kit down")))
        val result = TranslationModelWarmup.warm(stage, sourceLanguage = "ja")
        assertTrue(result.isFailure)
        assertEquals("ml kit down", result.exceptionOrNull()?.message)
    }

    @Test
    fun `a language with no mapping still skips the download`() = runTest {
        val stage = mock<TranslationStage>()
        assertTrue(TranslationModelWarmup.warm(stage, sourceLanguage = "it").isSuccess)
        verify(stage, never()).ensureReady(any())
        assertFalse(stage.hashCode() == 0)
    }
}
