package au.com.shiftyjelly.pocketcasts.ui.rename

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
        private val OLD_NAME = Regex(
            // The space between the two words is sometimes written as a real space,
            // an NBSP/narrow NBSP character, an XML entity (&#160;, &nbsp;) or an
            // Android escape (\u00A0). All of them are the old name.
            "Pocket(?:[\\s\u00A0\u202F]|&#160;|&#xA0;|&#xa0;|&nbsp;|\\\\u00[Aa]0|\\\\u202[Ff])Casts",
            RegexOption.IGNORE_CASE,
        )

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

        /** English value must not read "a Auris" — the article agrees with "an". */
        private val WRONG_ARTICLE = Regex("\\ba Auris\\b", RegexOption.IGNORE_CASE)

        /** Parses `include(":path")` entries from a settings.gradle.kts body. */
        fun includedModules(settingsText: String): List<String> = Regex("""include\(":(.+?)"\)""").findAll(settingsText)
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
                    .filter { dir -> dir.invariantSeparatorsPath.split("/").none { it == "build" } }
                    .toList()
                for (dir in resDirs) {
                    dir.listFiles { f -> f.isFile && f.extension == "xml" }.orEmpty().forEach { file ->
                        val text = file.readText()
                        fun flag(key: String, value: String) {
                            if (key in heldKeys) return
                            if (OLD_NAME.containsMatchIn(value)) {
                                offenders += "$module/${file.relativeTo(repoRoot)}: $key"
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
            "bookmarks_upsell_instructions",
            "bookmarks_upsell_instructions_early_access",
            "end_of_year_stories_plus_title",
            "files_plus_prompt",
            "folders_plus_prompt",
            "icons_plus_prompt",
            "themes_plus_prompt",
            "suggested_folders_plus_prompt",
            "up_next_shuffle_plus_prompt",
            "onboarding_patron_subscribe",
            "onboarding_plus_become_a_plus_member",
            "onboarding_plus_subscribe",
            "onboarding_upgrade_everything_you_love_about_pocket_casts_plus",
            "profile_cancel_confirm_item_plus",
            "referrals_send_guest_pass_title",
            "referrals_share_subject",
            "referrals_share_text",
            "transcript_generated_paywall_title",
            "winback_claimed_offer_message_2",
            "winback_claimed_offer_message_4",
            "winback_claimed_offer_message_6",
            "winback_offer_help_title",
            "winback_too_many_subscritpions_note",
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
        // The hold is per locale: every translated file that defines a held key
        // must still say the old name in that language.
        val resRoot = File(root, "modules/services/localization/src/main/res")
        val localeFiles = mutableListOf<File>()
        resRoot.listFiles()?.filterTo(localeFiles) { dir -> dir.isDirectory && dir.name.startsWith("values") }
        // Every file that defines a held key must pass on its own: collapsing the
        // files into one map would let whichever directory the filesystem lists
        // first decide the outcome for the others.
        val seen = mutableSetOf<String>()
        val missing = mutableListOf<String>()
        val notSaying = mutableListOf<String>()
        var defined = 0
        for (dir in localeFiles) {
            val file = File(dir, "strings.xml")
            if (!file.isFile) continue
            val entries = STRING_ENTRY.findAll(file.readText()).associate { it.groupValues[1] to it.groupValues[2] }
            for (key in heldKeys) {
                val value = entries[key] ?: continue
                defined++
                if (!OLD_NAME.containsMatchIn(value)) notSaying.add("${dir.name}:$key")
            }
            seen.addAll(entries.keys)
        }
        assertTrue("no held key found in any locale file", defined > 0)
        missing.addAll(heldKeys.filter { it !in seen })
        assertTrue("held keys missing from the locale files: $missing", missing.isEmpty())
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
                <string name="encoded_entity">Pocket&#160;Casts entity</string>
                <string name="encoded_escape">Pocket\u00A0Casts escape</string>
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
        // Entity- and escape-encoded spaces are still the old name.
        assertTrue(
            "the entity-encoded name must fail: $offenders",
            offenders.any { it.endsWith(": encoded_entity") },
        )
        assertTrue(
            "the escape-encoded name must fail: $offenders",
            offenders.any { it.endsWith(": encoded_escape") },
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
    fun englishValues_neverSayAAuris() {
        val offenders = mutableListOf<String>()
        val locales = listOf(
            "modules/services/localization/src/main/res/values/strings.xml",
            "modules/services/localization/src/main/res/values-en-rGB/strings.xml",
        )
        for (path in locales) {
            val file = File(root, path)
            val locale = requireNotNull(file.parentFile) { "no parent: $file" }.name
            if (locale != "values" && locale != "values-en-rGB") continue
            for (match in STRING_ENTRY.findAll(file.readText())) {
                if (WRONG_ARTICLE.containsMatchIn(match.groupValues[2])) {
                    offenders += "$locale/${match.groupValues[1]}"
                }
            }
        }
        assertTrue("\"a Auris\" in English values: $offenders", offenders.isEmpty())
    }

    @Test
    fun heldSet_containsPlusNames_sanity() {
        // The hold is on the paid-tier naming; these must never be "renamed" away.
        assertFalse(heldKeys.contains("profile_welcome_to_free"))
        assertTrue(heldKeys.contains("pocket_casts_plus"))
    }
}
