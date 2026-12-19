package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.TranslationStage
import kotlinx.coroutines.launch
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
    fun `ready arrives only after the translation download completes`() = runTest {
        val stage = mock<TranslationStage>()
        var installed = false
        val download = launch { installed = true }
        whenever(stage.isReady(any())).thenAnswer { installed }
        whenever(stage.startDownload(any())).thenReturn(download)
        assertTrue(TranslationModelWarmup.warm(stage, sourceLanguage = "zh").isSuccess)
        verify(stage).startDownload("zh")
        assertTrue("the warmup waited for the install", installed)
    }

    @Test
    fun `a failed download does not report ready`() = runTest {
        val stage = mock<TranslationStage>()
        whenever(stage.isReady(any())).thenReturn(false)
        whenever(stage.startDownload(any())).thenReturn(launch { /* install failed */ })
        val result = TranslationModelWarmup.warm(stage, sourceLanguage = "ja")
        assertTrue(result.isFailure)
    }

    @Test
    fun `an installed model starts no download and reports ready at once`() = runTest {
        val stage = mock<TranslationStage>()
        whenever(stage.isReady(any())).thenReturn(true)
        assertTrue(TranslationModelWarmup.warm(stage, sourceLanguage = "zh").isSuccess)
        verify(stage, never()).startDownload(any())
    }

    @Test
    fun `an en phone downloads no translation model`() = runTest {
        val stage = mock<TranslationStage>()
        assertTrue(TranslationModelWarmup.warm(stage, sourceLanguage = "en").isSuccess)
        verify(stage, never()).startDownload(any())
        verify(stage, never()).isReady(any())
    }

    @Test
    fun `a language with no mapping still skips the download`() = runTest {
        val stage = mock<TranslationStage>()
        assertTrue(TranslationModelWarmup.warm(stage, sourceLanguage = "it").isSuccess)
        verify(stage, never()).startDownload(any())
    }
}
