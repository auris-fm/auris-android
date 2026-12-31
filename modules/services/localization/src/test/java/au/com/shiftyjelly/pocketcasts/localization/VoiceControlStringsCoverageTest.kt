package au.com.shiftyjelly.pocketcasts.localization

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The voice-control UI strings must never fall back to English on a phone set to one of the
 * app's translated languages: the Settings row, the listening notification and the status
 * lines are ordinary UI text, not developer diagnostics.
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

    private fun keysMatching(text: String, prefix: String): List<String> = Regex("name=\"($prefix[^\"]+)\"").findAll(text).map { it.groupValues[1] }.toList()

    @Test
    fun `every translated locale carries every voice control key`() {
        assertTrue("no locale res folders found — test is running from the wrong directory", localeDirs.isNotEmpty())
        val keys = keysMatching(baseStrings, "voice_control_")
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
        // The channel id, the log tags and the log messages are the only literals allowed.
        val literals = stringLiterals(notificationManager).filterNot { literal ->
            literal == "voice_control_channel" ||
                literal.startsWith("[VoicePipeline]") ||
                literal.startsWith("Voice control notification")
        }
        assertEquals(
            "the notification manager must build its user-visible text from string resources",
            emptyList<String>(),
            literals,
        )

        val statusTable = File(
            root,
            "modules/features/settings/src/main/java/au/com/shiftyjelly/pocketcasts/settings/voice/VoiceControlStatus.kt",
        ).readText()
        // The table must return exactly these resource ids, in the rule order of the file.
        val expected = listOf(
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
        assertEquals(
            "the status table must return string resource ids, not English text",
            expected,
            Regex("LR\\.string\\.(voice_control_status_[a-z_]+)").findAll(statusTable).map { it.groupValues[1] }.toList(),
        )
        assertEquals(
            "the status table must not embed English text",
            emptyList<String>(),
            stringLiterals(statusTable).filter { Regex("[A-Za-z]+ [A-Za-z]+").containsMatchIn(it) },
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
