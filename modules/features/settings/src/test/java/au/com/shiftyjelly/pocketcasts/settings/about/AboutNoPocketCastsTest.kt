package au.com.shiftyjelly.pocketcasts.settings.about

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The About screen is Auris's face (release.md "Name": no Pocket Casts name or marks
 * in visible app text). These tests fail if any Pocket Casts branding comes back on
 * the About screen or in the Settings-reachable strings it shares: the share-with-
 * friends message (every locale) and the battery restriction page's learn-more link.
 */
class AboutNoPocketCastsTest {

    private val localizationDir: File = File("../../services/localization/src/main/res")
    private val imagesDir: File = File("../../services/images/src/main/res/drawable")

    /** Source with import/package lines stripped, so only shown code is judged. */
    private val aboutVisibleSource: String by lazy {
        aboutSource.lineSequence()
            .filter { !it.trimStart().startsWith("import ") && !it.trimStart().startsWith("package ") }
            .joinToString("\n")
    }

    private val aboutSource: String by lazy {
        val file = File("src/main/java/au/com/shiftyjelly/pocketcasts/settings/about/AboutFragment.kt")
        assertTrue("AboutFragment source not found at ${file.absolutePath}", file.exists())
        file.readText()
    }

    @Test
    fun `the About screen shows the Auris mark, not the Pocket Casts wordmark`() {
        assertFalse(
            "AboutFragment still resolves the Pocket Casts vertical wordmark (logo_title_vertical)",
            aboutVisibleSource.contains("logo_title_vertical"),
        )
        val logo = File(imagesDir, "auris_logo.xml")
        assertTrue("the Auris mark drawable auris_logo.xml is missing from the images module", logo.exists())
        val logoXml = logo.readText()
        assertFalse(
            "auris_logo.xml carries a gradient; the static mark must stay monochrome (visual-identity.md Logo)",
            logoXml.contains("<gradient"),
        )
        assertTrue(
            "AboutFragment does not draw the Auris mark (auris_logo)",
            aboutVisibleSource.contains("auris_logo"),
        )
        assertTrue(
            "AboutFragment does not tint the mark with the theme's primary text colour",
            aboutVisibleSource.contains("ColorFilter.tint(MaterialTheme.theme.colors.primaryText01)"),
        )
    }

    @Test
    fun `the website row opens auris, not pocketcasts`() {
        assertTrue("AboutFragment never opens https://auris.fm", aboutVisibleSource.contains("https://auris.fm"))
        assertFalse(
            "AboutFragment still opens or names pocketcasts.com",
            aboutVisibleSource.contains("pocketcasts.com"),
        )
    }

    @Test
    fun `the Instagram and X rows are gone`() {
        listOf(
            "instagram",
            "SettingsAboutInstagramTappedEvent",
            "x.com/pocketcasts",
            "SettingsAboutTwitterTappedEvent",
            "settings_about_instagram",
            "settings_about_x",
        ).forEach { token ->
            assertFalse("'$token' came back in AboutFragment", aboutVisibleSource.contains(token, ignoreCase = true))
        }
    }

    @Test
    fun `the share with friends message links auris fm in every locale`() {
        localizationDir.listFiles { file -> file.isDirectory && file.name.startsWith("values") }
            .orEmpty()
            .forEach { dir ->
                val strings = File(dir, "strings.xml")
                if (!strings.exists()) return@forEach
                val text = strings.readText()
                val message = Regex("name=\"settings_about_share_with_friends_message\"[^>]*>([^<]*)<")
                    .find(text)?.groupValues?.get(1) ?: return@forEach
                assertFalse(
                    "${dir.name} still shares a pocketcasts.com link",
                    message.contains("pocketcasts"),
                )
                assertTrue(
                    "${dir.name} share message does not link auris.fm",
                    message.contains("auris.fm"),
                )
            }
        // The authoring locale must exist and carry the link.
        val english = Regex("name=\"settings_about_share_with_friends_message\"[^>]*>([^<]*)<")
            .find(File(localizationDir, "values/strings.xml").readText())
        assertTrue("settings_about_share_with_friends_message is missing from values/strings.xml", english != null)
    }

    @Test
    fun `the battery learn more link points at Auris support`() {
        val strings = File(localizationDir, "values/strings.xml")
        assertTrue("default strings.xml not found at ${strings.absolutePath}", strings.exists())
        val url = Regex("name=\"settings_battery_learn_more_url\"[^>]*>([^<]*)<")
            .find(strings.readText())?.groupValues?.get(1)
        assertTrue("settings_battery_learn_more_url is missing", url != null)
        assertTrue(
            "settings_battery_learn_more_url still points at Pocket Casts support: $url",
            url!!.contains("auris.fm"),
        )
    }
}
