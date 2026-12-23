package au.com.shiftyjelly.pocketcasts.localization

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every onboarding string this app introduced must ship in every language the
 * app already has translations for: no onboarding screen may show English on
 * a non-English phone. When a new `onboarding_` key is added to
 * `values/strings.xml`, add it to [REQUIRED_KEYS] — this test then fails for
 * each locale whose `strings.xml` is missing it, instead of the phone falling
 * back to English silently.
 */
class OnboardingStringsCoverageTest {

    /** The onboarding keys introduced with the voice-onboarding work. */
    private val requiredKeys = listOf(
        "onboarding_voice_getting_ready",
        "onboarding_voice_getting_ready_progress",
        "onboarding_voice_needs_free_space",
        "onboarding_voice_download_failed",
        "onboarding_what_is_title",
        "onboarding_what_is_tab_ask",
        "onboarding_what_is_tab_jump",
        "onboarding_what_is_tab_find",
        "onboarding_what_is_ask_request",
        "onboarding_what_is_ask_reply",
        "onboarding_what_is_jump_request",
        "onboarding_what_is_jump_reply",
        "onboarding_what_is_find_request",
        "onboarding_what_is_find_reply",
        "onboarding_next",
        "onboarding_mic_privacy_title",
        "onboarding_mic_privacy_on_device",
        "onboarding_mic_privacy_cloud",
        "onboarding_mic_privacy_earbuds",
        "onboarding_mic_privacy_continue",
        "onboarding_sign_in_to_ask",
        "onboarding_language_offer_line",
        "onboarding_language_offer_title",
        "onboarding_guided_try_title",
        "onboarding_guided_try_instruction",
        "onboarding_guided_try_waiting",
        "onboarding_guided_try_listening",
        "onboarding_guided_try_confirmed",
        "onboarding_voice_channel",
        "onboarding_setup_step_of",
        "onboarding_setup_slogan",
    )

    /** Locale folders that carry real translations (English falls back to
     *  `values/`; `values-large*` hold qualifiers, not strings). */
    private val resRoot = File("src/main/res")
    private val localeDirs = resRoot
        .listFiles { f -> f.isDirectory && f.name.startsWith("values-") && !f.name.contains("large") }
        .orEmpty()
        .filter { File(it, "strings.xml").isFile }
        // English variants fall back to `values/` — nothing to translate.
        .filter { it -> !it.name.startsWith("values-en") }

    @Test
    fun `every translated locale carries every onboarding key`() {
        assertTrue("no locale res folders found — test is running from the wrong directory", localeDirs.isNotEmpty())
        val failures = mutableListOf<String>()
        for (dir in localeDirs) {
            val strings = File(dir, "strings.xml").readText()
            for (key in requiredKeys) {
                if (!strings.contains("name=\"$key\"")) failures += "${dir.name}/$key"
            }
        }
        assertTrue(
            "onboarding strings missing from locales:\n" + failures.joinToString("\n"),
            failures.isEmpty(),
        )
    }
}
