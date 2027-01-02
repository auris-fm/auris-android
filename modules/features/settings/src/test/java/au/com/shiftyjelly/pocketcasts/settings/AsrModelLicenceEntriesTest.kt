package au.com.shiftyjelly.pocketcasts.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The ASR recognizers downloaded by the app (SenseVoiceSmall and the Canary 180M
 * Flash conversion) are third-party model weights, not open-source libraries, so
 * they are absent from the generated aboutlibraries data. Their credit must be
 * visible to users on the acknowledgements screen: source and authors and the
 * retained SenseVoiceSmall name (FunASR Model License v1.1), and NVIDIA credit
 * with the licence link and the changed-files statement (CC BY 4.0).
 */
class AsrModelLicenceEntriesTest {

    @Test
    fun `sense voice small is credited with its authors and the FunASR licence`() {
        val library = senseVoiceSmallLibrary
        assertEquals("SenseVoiceSmall", library.name)
        assertEquals("FunAudioLLM / FunASR, Alibaba Group", library.organization?.name)
        val licence = library.licenses.single()
        val content = requireNotNull(licence.licenseContent)
        assertEquals("FunASR Model License v1.1", licence.name)
        assertTrue(
            "licence content must name the model, the authors and the conversion source",
            content.contains("SenseVoiceSmall") &&
                content.contains("FunAudioLLM") &&
                content.contains("sherpa-onnx"),
        )
        assertNotNull(licence.url)
    }

    @Test
    fun `canary 180m flash is credited with NVIDIA and the CC BY licence`() {
        val library = canaryFlashLibrary
        assertEquals("Canary 180M Flash (ONNX INT8 conversion)", library.name)
        assertEquals("NVIDIA", library.organization?.name)
        val licence = library.licenses.single()
        val content = requireNotNull(licence.licenseContent)
        assertEquals("CC BY 4.0", licence.name)
        assertTrue(
            "entry description must state the files were changed (converted)",
            library.description?.contains("converted to ONNX INT8") == true,
        )
        assertEquals("https://creativecommons.org/licenses/by/4.0/legalcode", licence.url)
    }

    @Test
    fun `both ASR model credits are included on the acknowledgements screen`() {
        // Repo-root discovery (same pattern as the release keep-rules guard): walk up from the
        // test working directory until settings.gradle.kts.
        var dir = java.io.File(requireNotNull(System.getProperty("user.dir")))
        while (!java.io.File(dir, "settings.gradle.kts").exists()) {
            dir = requireNotNull(dir.parentFile) { "repo root not found" }
        }
        val source = java.io.File(
            dir,
            "modules/features/settings/src/main/java/au/com/shiftyjelly/pocketcasts/settings/LicensesFragment.kt",
        ).readText()
        assertTrue(
            "the screen must include both ASR model credit entries",
            source.contains("senseVoiceSmallLibrary + canaryFlashLibrary"),
        )
    }
}
