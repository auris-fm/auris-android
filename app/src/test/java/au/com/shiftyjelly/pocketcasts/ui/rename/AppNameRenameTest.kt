package au.com.shiftyjelly.pocketcasts.ui.rename

import java.io.File
import org.junit.Test
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse

/**
 * The app-referential name was renamed to Auris (#core:#153). Where "Pocket Casts"
 * names this app, no locale's string may say the old name any more; the only values
 * that may still carry it are the explicitly held keys (Plus/Patron/paywall/
 * referrals/winback/Champion/testimonial strings, and the held legal/service text).
 *
 * The sweep runs over EVERY locale file so a future upstream merge that
 * reintroduces the old name under a renamed key goes red. The match is
 * NBSP/narrow-no-break-space aware and case-insensitive.
 */
class AppNameRenameTest {

    companion object {
        private val OLD_NAME = Regex("Pocket[\\s\u00A0\u202F]Casts", RegexOption.IGNORE_CASE)

        /** Resolves the repo root whether the test runs from app/ or the root. */
        private fun repoRoot(): File {
            val cwd = File(System.getProperty("user.dir") ?: ".")
            return if (File(cwd, "modules/services/localization/src/main/res/values/strings.xml").exists()) {
                cwd
            } else {
                val parent = requireNotNull(cwd.parentFile) { "cannot locate the localization module from $cwd" }
                require(File(parent, "modules/services/localization/src/main/res/values/strings.xml").exists()) {
                    "cannot locate the localization module from $cwd"
                }
                parent
            }
        }

        private val localizationRes: File = File(
        repoRoot(),
        "modules/services/localization/src/main/res",
    )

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

    private val stringFiles: List<File> =
        localizationRes.listFiles { f -> f.isDirectory && f.name.startsWith("values") }
            .orEmpty()
            .map { File(it, "strings.xml") }
            .filter { it.exists() }

    private fun parseEntries(file: File): List<Pair<String, String>> {
        val text = file.readText()
        val regex = Regex("""<string name="([^"]+)"[^>]*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
        return regex.findAll(text).map { it.groupValues[1] to it.groupValues[2] }.toList()
    }

    @Test
    fun renamedKeys_doNotSayPocketCasts_inAnyLocale() {
        assertTrue("no localization string files found", stringFiles.isNotEmpty())
        val offenders = mutableListOf<String>()
        for (file in stringFiles) {
            val locale = requireNotNull(file.parentFile) { "string file has no parent: $file" }.name
            for ((key, value) in parseEntries(file)) {
                if (key in heldKeys) continue
                if (OLD_NAME.containsMatchIn(value)) offenders += "$locale/$key"
            }
        }
        assertTrue(
            "renamed keys still say the old name: $offenders",
            offenders.isEmpty(),
        )
    }

    @Test
    fun heldKeys_stillSayPocketCasts() {
        val default = File(localizationRes, "values/strings.xml")
        val entries = parseEntries(default).toMap()
        val missing = heldKeys.filter { it !in entries }
        val notSaying = heldKeys.filter { key -> entries[key]?.let { !OLD_NAME.containsMatchIn(it) } == true }
        assertTrue("held keys missing from default locale: $missing", missing.isEmpty())
        assertTrue("held keys no longer say the old name: $notSaying", notSaying.isEmpty())
    }

    @Test
    fun heldSet_containsPlusNames_sanity() {
        // The hold is on the paid-tier naming; these must never be "renamed" away.
        assertFalse(heldKeys.contains("profile_welcome_to_free"))
        assertTrue(heldKeys.contains("pocket_casts_plus"))
    }
}
