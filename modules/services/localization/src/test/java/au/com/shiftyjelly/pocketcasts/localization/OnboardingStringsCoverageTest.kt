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
        "onboarding_sign_in_to_ask",
        "onboarding_language_offer_line",
        "onboarding_guided_try_title",
        "onboarding_guided_try_instruction",
        "onboarding_voice_channel",
        "onboarding_setup_step_of",
        "onboarding_setup_slogan",
        "onboarding_setup_headset_title",
        "onboarding_setup_headset_body",
        "onboarding_setup_headset_connected",
        "onboarding_setup_headset_connected_named",
        "onboarding_setup_headset_waiting",
        "onboarding_setup_headset_waiting_body",
        "onboarding_setup_headset_no_mic_hint",
        "onboarding_setup_listen_without_voice",
        "onboarding_setup_continue",
        "onboarding_setup_microphone_title",
        "onboarding_setup_microphone_body",
        "onboarding_setup_microphone_external_title",
        "onboarding_setup_microphone_external",
        "onboarding_setup_microphone_on_device_title",
        "onboarding_setup_microphone_on_device",
        "onboarding_setup_microphone_router_title",
        "onboarding_setup_microphone_router",
        "onboarding_setup_allow_microphone",
        "onboarding_setup_wake_title",
        "onboarding_setup_wake_body",
        "onboarding_setup_wake_word_detected",
        "onboarding_setup_wake_prompt",
        "onboarding_setup_listening",
        "onboarding_setup_heard_you",
        "onboarding_setup_heard_confirmation",
        "onboarding_setup_wake_hint",
        "onboarding_setup_say_pause",
        "onboarding_setup_say_play",
        "onboarding_setup_say_skip",
        "onboarding_setup_account_lead",
        "onboarding_setup_account_example_question",
        "onboarding_setup_account_no_account",
        "onboarding_setup_account_age_notice",
        "onboarding_setup_terms_link",
        "onboarding_setup_privacy_link",
        "onboarding_setup_account_guest",
        "onboarding_continue_with_google_unavailable",
        "onboarding_setup_sign_in_connection_error",
        // The email sign-in page shown inside setup must translate in every locale too.
        "sign_in_email_code_title",
        "sign_in_email_code_sent",
        "sign_in_email_code_field",
        "sign_in_email_code_submit",
        "sign_in_email_code_resend",
        "sign_in_email_code_change_email",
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

    @Test
    fun `the age notice in every locale keeps both link placeholders`() {
        // One wording for every device, Google available or not: the notice stays valid because
        // the disabled Google button keeps its device note.
        assertTrue("no locale res folders found — test is running from the wrong directory", localeDirs.isNotEmpty())
        val failures = mutableListOf<String>()
        for (dir in localeDirs) {
            val match = Regex("name=\"onboarding_setup_account_age_notice\">([^<]*)</string>")
                .find(File(dir, "strings.xml").readText())
            val sentence = match?.groupValues?.get(1)
            if (sentence == null || !sentence.contains("%1\$s") || !sentence.contains("%2\$s")) {
                failures += "${dir.name}/onboarding_setup_account_age_notice"
            }
        }
        assertTrue(
            "age notices missing the link placeholders:\n" + failures.joinToString("\n"),
            failures.isEmpty(),
        )
    }

    @Test
    fun `the sent sentence in every locale keeps the email placeholder`() {
        assertTrue("no locale res folders found — test is running from the wrong directory", localeDirs.isNotEmpty())
        val failures = mutableListOf<String>()
        for (dir in localeDirs) {
            val match = Regex("name=\"sign_in_email_code_sent\">([^<]*)</string>")
                .find(File(dir, "strings.xml").readText())
            val sentence = match?.groupValues?.get(1)
            if (sentence == null || !sentence.contains("%1\$s")) {
                failures += "${dir.name}/sign_in_email_code_sent"
            }
        }
        assertTrue(
            "sent sentences missing the email placeholder:\n" + failures.joinToString("\n"),
            failures.isEmpty(),
        )
    }
}
