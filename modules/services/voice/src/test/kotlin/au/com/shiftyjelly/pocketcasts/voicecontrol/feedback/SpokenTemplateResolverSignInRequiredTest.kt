@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package au.com.shiftyjelly.pocketcasts.voicecontrol.feedback

import android.content.Context
import androidx.test.core.app.ApplicationProvider.getApplicationContext
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Task: a signed-out user's question is refused client-side with the spec's "Sign in to ask
 * about episodes" line (core docs/specs/onboarding.md) — never sent, and never the generic
 * "sorry, I couldn't complete that request". The wording is iOS's per-locale
 * `general.sign_in_required` copy verbatim, so the two apps say the same thing. This pins the
 * resolver to those lines for every supported response language.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpokenTemplateResolverSignInRequiredTest {

    private fun assertSignInLine(qualifiers: String, expected: String) {
        Locale.setDefault(Locale.forLanguageTag(qualifiers))
        RuntimeEnvironment.setQualifiers(qualifiers)
        val resolver = SpokenTemplateResolver(getApplicationContext<Context>())
        // The default table is ENGLISH BY CONTRACT; the utterance's language picks the wording.
        assertEquals(
            "default line is English on any UI locale",
            "Sign in to ask about episodes",
            resolver.resolve("general.sign_in_required"),
        )
        val spoken = resolver.resolveLocalized("general.sign_in_required", qualifiers.substringBefore('-')).text
        assertEquals(expected, spoken)
        assertTrue("not the generic line", !spoken.contains("couldn't complete", ignoreCase = true))
    }

    @Test
    fun `english says sign in to ask`() = assertSignInLine("en", expected = "Sign in to ask about episodes")

    @Test
    fun `german says sign in to ask`() = assertSignInLine("de", expected = "Du musst dich anmelden, um das zu fragen.")

    @Test
    fun `spanish says sign in to ask`() = assertSignInLine("es", expected = "Necesitas iniciar sesión para preguntar eso.")

    @Test
    fun `french says sign in to ask`() = assertSignInLine("fr", expected = "Connecte-toi pour poser cette question.")

    @Test
    fun `japanese says sign in to ask`() = assertSignInLine("ja", expected = "それについて質問するにはサインインが必要です。")

    @Test
    fun `korean says sign in to ask`() = assertSignInLine("ko", expected = "이렇게 물어보려면 로그인이 필요해요.")

    @Test
    fun `chinese says sign in to ask`() = assertSignInLine("zh", expected = "要问这个，需要先登录。")

    @Test
    fun `cantonese says sign in to ask`() = assertSignInLine("yue", expected = "想問呢個，要先登入。")
}
