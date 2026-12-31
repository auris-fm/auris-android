package au.com.shiftyjelly.pocketcasts.settings.about

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The About screen no longer shows the Automattic family row, the Automattic logo or the
 * "Work with us" link. This scans AboutFragment (the screen's one source) and fails if any
 * of them comes back.
 */
class AboutNoAutomatticTest {

    private val aboutSource: String by lazy {
        val file = File("src/main/java/au/com/shiftyjelly/pocketcasts/settings/about/AboutFragment.kt")
        assertTrue("AboutFragment source not found at ${file.absolutePath}", file.exists())
        file.readText()
    }

    @Test
    fun `no Automattic wording or links are shown on the About screen`() {
        // com.automattic.eventhorizon is the analytics library's package name, not
        // something the screen shows; check the wording and the outbound links.
        listOf(
            "Automattic family",
            "automattic.com",
        ).forEach { token ->
            assertTrue(
                "'$token' came back in AboutFragment",
                !aboutSource.contains(token, ignoreCase = true),
            )
        }
    }

    @Test
    fun `the Automattic family row, logo and work with us link are gone`() {
        listOf(
            "about_logo_automattic",
            "settings_about_automattic_family",
            "settings_about_work_with_us",
            "settings_about_work_from_anywhere",
            "SettingsAboutAutomatticFamilyTappedEvent",
            "SettingsAboutWorkWithUsTappedEvent",
            "automattic.com",
            "WorkWithUs",
        ).forEach { token ->
            assertTrue(
                "'$token' came back in AboutFragment",
                !aboutSource.contains(token),
            )
        }
    }
}
