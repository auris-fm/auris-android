package au.com.shiftyjelly.pocketcasts.ui.rename

import java.io.File
import org.junit.Test
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse

/**
 * The app-referential name was renamed to Auris. Where "Pocket Casts" names
 * this app, no user-visible resource value may say the old name any more; the
 * only values that may still carry it are the explicitly held keys
 * (Plus/Patron/paywall/referrals/winback/Champion/testimonial strings, and
 * the held legal/service text).
 *
 * The sweep runs over EVERY res/values* XML of every module the settings file
 * includes, so a future upstream merge that reintroduces the old name under a
 * renamed key goes red. The match is NBSP/narrow-no-break-space aware and
 * case-insensitive, and covers <string> values plus the <item> children of
 * <plurals> and <string-array> (reported under the parent's name — the items
 * themselves carry no name attribute).
 */
class AppNameRenameTest {

    companion object {
        private val OLD_NAME = Regex("Pocket[\\s\u00A0\u202F]Casts", RegexOption.IGNORE_CASE)

        private val STRING_ENTRY = Regex(
            """<string\s[^>]*name="([^"]+)"[^>]*>(.*?)</string>""",
            RegexOption.DOT_MATCHES_ALL,
        )

        /** <plurals> and <string-array> groups; their <item> children have no name. */
        private val GROUP_ENTRY = Regex(
            """<(plurals|string-array)\s[^>]*name="([^"]+)"[^>]*>(.*?)</\1>""",
            RegexOption.DOT_MATCHES_ALL,
        )

        private val ITEM = Regex("""<item[^>]*>(.*?)</item>""", RegexOption.DOT_MATCHES_ALL)

        /** Parses `include(":path")` entries from a settings.gradle.kts body. */
        fun includedModules(settingsText: String): List<String> =
            Regex("""include\(":(.+?)"\)""").findAll(settingsText)
                .map { it.groupValues[1] }
                .filter { it != "buildSrc" }
                .toList()

        /**
         * Sweeps every res/values* XML of the given modules under [repoRoot].
         * Returns "module/path: name" for every non-held value carrying the old name.
         */
        fun sweep(repoRoot: File, modules: List<String>): List<String> {
            val offenders = mutableListOf<String>()
            for (module in modules) {
                val moduleDir = File(repoRoot, module.replace(':', '/'))
                val resDirs = moduleDir.walkTopDown()
                    .filter { it.isDirectory && it.name.startsWith("values") && it.parentFile?.name == "res" }
                    .toList()
                for (dir in resDirs) {
                    dir.listFiles { f -> f.isFile && f.extension == "xml" }.orEmpty().forEach { file ->
                        val text = file.readText()
                        fun flag(key: String, value: String) {
                            if (key in heldKeys) return
                            if (OLD_NAME.containsMatchIn(value)) {
                                offenders += "${module}/${file.relativeTo(repoRoot)}: $key"
                            }
                        }
                        for (match in STRING_ENTRY.findAll(text)) flag(match.groupValues[1], match.groupValues[2])
                        for (match in GROUP_ENTRY.findAll(text)) {
                            val parentName = match.groupValues[2]
                            for (item in ITEM.findAll(match.groupValues[3])) flag(parentName, item.groupValues[1])
                        }
                    }
                }
            }
            return offenders
        }

        /** Resolves the repo root whether the test runs from app/ or the root. */
        private fun repoRoot(): File {
            val cwd = File(System.getProperty("user.dir") ?: ".")
            return if (File(cwd, "settings.gradle.kts").exists() && File(cwd, "modules/services/localization").exists()) {
                cwd
            } else {
                val parent = requireNotNull(cwd.parentFile) { "cannot locate the repo root from $cwd" }
                require(File(parent, "settings.gradle.kts").exists()) { "cannot locate the repo root from $cwd" }
                parent
            }
        }

        private val root: File = repoRoot()

        private val settingsText: String = File(root, "settings.gradle.kts").readText()

        /** Keys whose value may still say the old name, per the rename ruling. */
        val heldKeys: Set<String> = setOf(
            "pocket_casts_plus",
            "pocket_casts_patron",
            "pocket_casts_champion",
            "pocket_casts_plus_badge",
            "pocket_casts_patron_badge",
            "get_pocket_casts_plus",
            "banner_ad_plus_prompt",
            "skip_chapters_plus_prompt",
            "chapters_generated_upsell_message",
            "supporter_paid_type_exclusive",
            "supporter_paid_type_noads_exclusive",
            "profile_feature_requires",
            "profile_feature_try_trial",
            "profile_get_plus",
            "profile_help_support",
            "profile_license_agreement",
            "profile_plus_thankyou",
            "profile_promo_sign_in_or_create_summary",
            "profile_promo_sign_up_for_plus",
            "profile_sub_cancel_hint1",
            "profile_sub_from_android",
            "profile_sub_from_web",
            "profile_welcome_to_plus",
            "plus_learn_more_about_plus",
            "plus_trial_finished",
            "plus_trial_finished_continue",
            "plus_trial_finished_locked",
            "plus_upgrade_to_pocket_casts_plus",
            "settings_get_plus_and_more",
        )
    }

    @Test
    fun renamedKeys_doNotSayPocketCasts_inAnyIncludedModule() {
        val modules = includedModules(settingsText)
        assertTrue("no included modules parsed from settings", modules.size > 10)
        val offenders = sweep(root, modules)
        assertTrue(
            "renamed values still say the old name: $offenders",
            offenders.isEmpty(),
        )
    }

    @Test
    fun heldKeys_stillSayPocketCasts() {
        val default = File(root, "modules/services/localization/src/main/res/values/strings.xml")
        val entries = STRING_ENTRY.findAll(default.readText())
            .map { it.groupValues[1] to it.groupValues[2] }
            .toMap()
        val missing = heldKeys.filter { it !in entries }
        val notSaying = heldKeys.filter { key -> entries[key]?.let { !OLD_NAME.containsMatchIn(it) } == true }
        assertTrue("held keys missing from default locale: $missing", missing.isEmpty())
        assertTrue("held keys no longer say the old name: $notSaying", notSaying.isEmpty())
    }

    @Test
    fun aFixtureModuleCarryingTheName_failsTheSweep() {
        val fixtureRoot = kotlin.io.path.createTempDirectory("fixturemod").toFile()
        val fixture = File(fixtureRoot, "fixturemod/src/main/res/values/strings.xml")
        requireNotNull(fixture.parentFile).mkdirs()
        fixture.writeText(
            """
            <resources>
                <string name="app_name">Pocket Casts</string>
                <plurals name="dirty_items">
                    <item quantity="one">One Pocket Casts item</item>
                    <item quantity="other">%d clean items</item>
                </plurals>
                <plurals name="clean_items">
                    <item quantity="one">One Auris item</item>
                </plurals>
                <string-array name="dirty_array">
                    <item>Pocket Casts</item>
                    <item>Auris</item>
                </string-array>
            </resources>
            """.trimIndent(),
        )
        val modules = listOf(":fixturemod")
        val offenders = sweep(fixtureRoot, modules)
        assertTrue(
            "the fixture string carrying the old name must fail: $offenders",
            offenders.any { it.endsWith(": app_name") },
        )
        // A plurals item has no name of its own: the PARENT must be flagged.
        assertTrue(
            "the dirty plurals parent must be flagged: $offenders",
            offenders.any { it.endsWith(": dirty_items") },
        )
        assertTrue(
            "the dirty string-array parent must be flagged: $offenders",
            offenders.any { it.endsWith(": dirty_array") },
        )
        // The plurals whose items are clean must not be flagged.
        assertTrue(offenders.none { it.contains("clean_items") })
    }

    @Test
    fun heldSet_containsPlusNames_sanity() {
        // The hold is on the paid-tier naming; these must never be "renamed" away.
        assertFalse(heldKeys.contains("profile_welcome_to_free"))
        assertTrue(heldKeys.contains("pocket_casts_plus"))
    }
}
