package au.com.shiftyjelly.pocketcasts.preferences

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.net.URI

/**
 * The legal links point at Auris's own terms and privacy pages.
 *
 * These two constants are the only place the app names those pages: Settings, About, the TV and
 * automotive builds, the watch and the onboarding upgrade screen all read them, so a test here
 * covers every surface at once. Before this they pointed at Pocket Casts support articles, which
 * describe a different product and a different data policy.
 */
class AurisLegalLinksTest {
    private fun pathOf(url: String): String = URI(url).path

    @Test
    fun `terms of service is Auris's own terms page`() {
        assertEquals("https://auris.fm/terms", Settings.INFO_TOS_URL)
        assertEquals("/terms", pathOf(Settings.INFO_TOS_URL))
    }

    @Test
    fun `privacy policy is Auris's own privacy page`() {
        assertEquals("https://auris.fm/privacy", Settings.INFO_PRIVACY_URL)
        assertEquals("/privacy", pathOf(Settings.INFO_PRIVACY_URL))
    }

    @Test
    fun `legal links do not point at another product's site`() {
        for (url in listOf(Settings.INFO_TOS_URL, Settings.INFO_PRIVACY_URL)) {
            assertEquals("auris.fm", URI(url).host)
            assertFalse("legal link still points at Pocket Casts: $url", url.contains("pocketcasts"))
        }
    }
}