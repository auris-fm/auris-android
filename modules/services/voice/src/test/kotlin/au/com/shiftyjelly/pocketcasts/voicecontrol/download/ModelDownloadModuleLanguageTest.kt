package au.com.shiftyjelly.pocketcasts.voicecontrol.download

import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackend
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.AsrBackendSelector
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.ModelSpec
import au.com.shiftyjelly.pocketcasts.voicecontrol.asr.VoiceLanguage
import au.com.shiftyjelly.pocketcasts.voicecontrol.model.ModelManager
import java.util.Locale
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * The disk verifier's translation-model check must ask about the language voice runs in —
 * the chosen one, or the phone's locale — the same language the ASR backend is selected for.
 */
class ModelDownloadModuleLanguageTest {

    private class RecordingAvailability : TranslationModelAvailability {
        val checked = mutableListOf<String>()

        override fun isReady(sourceLanguage: String): Boolean {
            checked += sourceLanguage
            return true
        }

        override suspend fun awaitInitialLoad() = Unit
    }

    private suspend fun verifier(
        phoneLocale: Locale,
        chosenLanguage: String,
        availability: RecordingAvailability,
    ): DiskVerifier {
        val manager = mock<ModelManager>()
        whenever(manager.isLfmModelReady()).thenReturn(true)
        whenever(manager.isModelReadyVerified(any())).thenReturn(true)
        val backend = mock<AsrBackend>()
        whenever(backend.requiredModel).thenReturn(ModelSpec(files = emptyList(), targetDir = "test"))
        val selector = mock<AsrBackendSelector>()
        whenever(selector.select()).thenReturn(backend)
        return ModelDownloadModule.provideVerifyReadyOnDisk(
            manager = manager,
            selector = selector,
            translationAvailability = availability,
            voiceLanguage = VoiceLanguage(currentLocale = { phoneLocale }, languageOverride = { chosenLanguage }),
        )
    }

    @Test
    fun `the translation model checked is the chosen language on an English phone`() = runTest {
        val availability = RecordingAvailability()
        val check = verifier(phoneLocale = Locale.ENGLISH, chosenLanguage = "ja", availability = availability)

        assertTrue(check())
        assertEquals(listOf("ja"), availability.checked)
    }

    @Test
    fun `without a chosen language the translation model checked is the phone locale`() = runTest {
        val availability = RecordingAvailability()
        val check = verifier(phoneLocale = Locale.CHINESE, chosenLanguage = "", availability = availability)

        assertTrue(check())
        assertEquals(listOf("zh"), availability.checked)
    }
}
