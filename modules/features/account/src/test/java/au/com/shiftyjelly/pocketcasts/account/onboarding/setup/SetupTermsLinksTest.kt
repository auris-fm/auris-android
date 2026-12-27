package au.com.shiftyjelly.pocketcasts.account.onboarding.setup

import au.com.shiftyjelly.pocketcasts.preferences.Settings
import org.junit.Assert.assertEquals
import org.junit.Test

/** The terms line's links sit exactly where the sentence's placeholders stand, in any order. */
@OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)
class SetupTermsLinksTest {
    private fun urlAt(text: androidx.compose.ui.text.AnnotatedString, at: Int): String? =
        text.getLinkAnnotations(0, text.length)
            .firstOrNull { at >= it.start && at < it.end }
            ?.item?.let { it as? androidx.compose.ui.text.LinkAnnotation.Url }?.url

    @Test
    fun `links land on the placeholder positions in the pattern's order`() {
        val text = buildTermsLinks(
            pattern = "agree to our %1\$s and %2\$s.",
            termsName = "Terms of Service",
            privacyName = "Privacy Policy",
            onTerms = {},
            onPrivacy = {},
        )
        assertEquals("agree to our Terms of Service and Privacy Policy.", text.text)
        val termsAt = text.text.indexOf("Terms of Service")
        val privacyAt = text.text.indexOf("Privacy Policy")
        assertEquals(Settings.INFO_TOS_URL, urlAt(text, termsAt))
        assertEquals(Settings.INFO_PRIVACY_URL, urlAt(text, privacyAt))
    }

    @Test
    fun `a locale that puts privacy first is linked in its own order`() {
        val text = buildTermsLinks(
            pattern = "%2\$s と %1\$s に同意します。",
            termsName = "利用規約",
            privacyName = "プライバシーポリシー",
            onTerms = {},
            onPrivacy = {},
        )
        assertEquals("プライバシーポリシー と 利用規約 に同意します。", text.text)
        val termsAt = text.text.indexOf("利用規約")
        val privacyAt = text.text.indexOf("プライバシーポリシー")
        assertEquals(Settings.INFO_TOS_URL, urlAt(text, termsAt))
        assertEquals(Settings.INFO_PRIVACY_URL, urlAt(text, privacyAt))
    }

    @Test
    fun `a missing placeholder renders the sentence without a crash`() {
        val text = buildTermsLinks(
            pattern = "no placeholders here",
            termsName = "Terms of Service",
            privacyName = "Privacy Policy",
            onTerms = {},
            onPrivacy = {},
        )
        assertEquals("no placeholders here", text.text)
    }
}
