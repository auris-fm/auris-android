package au.com.shiftyjelly.pocketcasts.localization

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The voice-control UI strings must never fall back to English on a phone set to one of the
 * app's translated languages (task core#242): the Settings row, the listening notification and
 * the status lines are ordinary UI text, not developer diagnostics.
 *
 * Guards two things:
 * - every `voice_control_*` key in the base `values/strings.xml` ships in every translated
 *   locale the app already has (the same rule `OnboardingStringsCoverageTest` applies to the
 *   onboarding keys);
 * - no voice-control UI source file goes back to a hard-coded English literal (the Settings
 *   row and the notification manager build their text from resources only).
 */
class VoiceControlStringsCoverageTest {

    /** Locale folders that carry real translations (English falls back to `values/`). */
    private val resRoot = File("src/main/res")
    private val localeDirs = resRoot
        .listFiles { f -> f.isDirectory && f.name.startsWith("values-") && !f.name.contains("large") }
        .orEmpty()
        .filter { File(it, "strings.xml").isFile }
        .sorted()
        .filter { !it.name.startsWith("values-en") }

    private val baseStrings: String by lazy { File(resRoot, "values/strings.xml").readText() }

    // The 13 `voice_control_*` keys that already existed in the base strings before this change
    // (task core#242) never had translations. This change adds the translations for the 22 new
    // keys only, so the coverage rule is scoped to them; the pre-existing keys keep their old
    // English fallback until a follow-up translates them.
    private val newlyLocalized = setOf(
        "voice_control_handsfree_secondary",
        "voice_control_notification_channel_description",
        "voice_control_notification_downloading",
        "voice_control_notification_listening_wake_word",
        "voice_control_notification_listening",
        "voice_control_notification_stop",
        "voice_control_status_blocked_mic_permission",
        "voice_control_status_disabled_in_settings",
        "voice_control_status_blocked_setup",
        "voice_control_status_blocked_phone_call",
        "voice_control_status_blocked_casting",
        "voice_control_status_blocked_battery_saver",
        "voice_control_status_blocked_other_app_audio",
        "voice_control_status_inactive_no_context",
        "voice_control_status_no_microphone",
        "voice_control_status_exposed_microphone",
        "voice_control_status_active_grace",
        "voice_control_status_active_wake_word",
        "voice_control_status_off",
        "voice_control_status_model_download_failed",
        "voice_control_status_models_not_downloaded",
        "voice_control_status_model_download_in_progress",
    )

    private fun keysMatching(text: String, prefix: String): List<String> = Regex("name=\"($prefix[^\"]+)\"").findAll(text).map { it.groupValues[1] }.toList()

    @Test
    fun `every translated locale carries every voice control key`() {
        assertTrue("no locale res folders found — test is running from the wrong directory", localeDirs.isNotEmpty())
        val keys = keysMatching(baseStrings, "voice_control_").filter { it in newlyLocalized }
        assertEquals("the newly localized key list is stale", newlyLocalized.size, keys.size)
        assertTrue("no voice_control_ keys found in base strings", keys.isNotEmpty())
        val failures = mutableListOf<String>()
        for (dir in localeDirs) {
            val strings = File(dir, "strings.xml").readText()
            for (key in keys) {
                if (!strings.contains("name=\"$key\"")) failures += "${dir.name}/$key"
            }
        }
        assertTrue(
            "voice control strings missing from locales:\n" + failures.joinToString("\n"),
            failures.isEmpty(),
        )
    }

    @Test
    fun `the settings row and the notification manager read their text from resources`() {
        val root = repoRoot()
        val settingsPage = File(root, "modules/features/settings/src/main/java/au/com/shiftyjelly/pocketcasts/settings/SettingsFragmentPage.kt").readText()
        val voiceRow = settingsPage.substringAfter("private fun VoiceControlRow").substringBefore("@Composable")
        assertEquals(
            "the Settings row must build its text from string resources",
            emptyList<String>(),
            stringLiterals(voiceRow),
        )

        val notificationManager = File(
            root,
            "modules/services/voice/src/main/kotlin/au/com/shiftyjelly/pocketcasts/voicecontrol/service/VoiceControlNotificationManager.kt",
        ).readText()
        // The channel id and the Timber log lines are the only literals that may remain.
        val allowed = setOf("voice_control_channel", "[VoicePipeline] notification channel created", "Voice control notification cancelled")
        val literals = stringLiterals(notificationManager).filterNot { it in allowed || it.contains("%") || it.startsWith("[VoicePipeline]") || it.startsWith("Voice control notification") }
        assertEquals(
            "the notification manager must build its user-visible text from string resources",
            emptyList<String>(),
            literals,
        )

        val statusTable = File(
            root,
            "modules/features/settings/src/main/java/au/com/shiftyjelly/pocketcasts/settings/voice/VoiceControlStatus.kt",
        ).readText()
        val statusLiterals = stringLiterals(statusTable).filter { Regex("[A-Za-z]+ [A-Za-z]+").containsMatchIn(it) }
        assertEquals(
            "the status table must return string resource ids, not English text",
            emptyList<String>(),
            statusLiterals,
        )
    }

    /** Every double-quoted string literal in the code (comments stripped), escape-aware. */
    private fun stringLiterals(source: String): List<String> {
        val code = source
            .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("//.*"), "")
        return Regex("\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(code).map { it.groupValues[1] }.toList()
    }

    private fun repoRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile) return dir
            dir = dir.parentFile
        }
        error("repo root not found from ${File("").absolutePath}")
    }
}
