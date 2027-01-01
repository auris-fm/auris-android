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
 * Task: a signed-out cloud turn refused `unauthorized` must speak the spec's
 * "Sign in to ask about episodes" line (core docs/specs/onboarding.md), not the generic
 * "sorry, I couldn't complete that request" — the generic line tells the user nothing they
 * can act on, when the one useful action is signing in. Pins the resolver to the per-locale
 * line for every supported response language.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpokenTemplateResolverUnauthorizedTest {

    private fun assertUnauthorizedLine(qualifiers: String, expected: String) {
        Locale.setDefault(Locale.forLanguageTag(qualifiers))
        RuntimeEnvironment.setQualifiers(qualifiers)
        val resolver = SpokenTemplateResolver(getApplicationContext<Context>())
        // The default table is ENGLISH BY CONTRACT; the utterance's language picks the wording.
        assertEquals(
            "default line is English on any UI locale",
            "Sign in to ask about episodes.",
            resolver.resolve("cloud_error_unauthorized"),
        )
        val spoken = resolver.resolveLocalized("cloud_error_unauthorized", qualifiers.substringBefore('-')).text
        assertEquals(expected, spoken)
        assertTrue("not the generic line", !spoken.contains("couldn't complete", ignoreCase = true))
    }

    @Test
    fun `english says sign in to ask`() = assertUnauthorizedLine("en", expected = "Sign in to ask about episodes.")

    @Test
    fun `german says sign in to ask`() = assertUnauthorizedLine("de", expected = "Melde dich an, um nach Episoden zu fragen.")

    @Test
    fun `spanish says sign in to ask`() = assertUnauthorizedLine("es", expected = "Inicia sesión para preguntar por episodios.")

    @Test
    fun `french says sign in to ask`() = assertUnauthorizedLine("fr", expected = "Connecte-toi pour poser des questions sur les épisodes.")

    @Test
    fun `japanese says sign in to ask`() = assertUnauthorizedLine("ja", expected = "エピソードについて質問するにはサインインしてください。")

    @Test
    fun `korean says sign in to ask`() = assertUnauthorizedLine("ko", expected = "에피소드를 물어보려면 로그인하세요.")

    @Test
    fun `chinese says sign in to ask`() = assertUnauthorizedLine("zh", expected = "登录后即可询问节目内容。")

    @Test
    fun `cantonese says sign in to ask`() = assertUnauthorizedLine("yue", expected = "登入之後就可以問節目內容。")
}
