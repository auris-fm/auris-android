package au.com.shiftyjelly.pocketcasts.voicecontrol.asr

import dagger.Lazy
import java.util.Locale
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AsrBackendSelectorTest {

    private lateinit var senseVoiceBackend: SenseVoiceBackend
    private lateinit var canaryFlashBackend: CanaryFlashBackend
    private lateinit var selector: AsrBackendSelector

    private fun <T> lazyOf(value: T): Lazy<T> = object : Lazy<T> {
        override fun get(): T = value
    }

    private fun buildSelector(
        locale: Locale = locale("en"),
        languageOverride: String = "",
    ): AsrBackendSelector = AsrBackendSelector(
        senseVoiceBackend = lazyOf(senseVoiceBackend),
        canaryFlashBackend = lazyOf(canaryFlashBackend),
        voiceLanguage = VoiceLanguage(currentLocale = { locale }, languageOverride = { languageOverride }),
    )

    @Test
    fun `the intro offer's language override wins over the OS locale`() {
        // Italian phone, Japanese chosen in the offer: the Japanese-capable backend.
        assertSame(senseVoiceBackend, buildSelector(locale = locale("it"), languageOverride = "ja").select())
        // Italian phone, no override: unsupported, no backend.
        assertNull(buildSelector(locale = locale("it")).select())
        // Override must be a supported language to take effect.
        assertNull(buildSelector(locale = locale("it"), languageOverride = "pt").select())
    }

    private fun locale(tag: String): Locale = Locale.forLanguageTag(tag)

    @Before
    fun setUp() {
        senseVoiceBackend = SenseVoiceBackend()
        canaryFlashBackend = CanaryFlashBackend(
            voiceLanguage = VoiceLanguage(currentLocale = { Locale.getDefault() }, languageOverride = { "" }),
        )
        selector = buildSelector()
    }

    @Test
    fun `english locale selects senseVoiceBackend fast path`() {
        assertSame(senseVoiceBackend, selector.select())
    }

    @Test
    fun `cjk locale selects senseVoiceBackend`() {
        for (lang in listOf("zh", "ja", "ko", "yue")) {
            selector = buildSelector(locale(lang))
            assertSame(senseVoiceBackend, selector.select())
        }
    }

    @Test
    fun `german locale selects canaryFlashBackend`() {
        selector = buildSelector(locale("de"))
        assertSame(canaryFlashBackend, selector.select())
    }

    @Test
    fun `french and spanish locales select canaryFlashBackend`() {
        for (lang in listOf("fr", "es")) {
            selector = buildSelector(locale(lang))
            assertSame(canaryFlashBackend, selector.select())
        }
    }

    @Test
    fun `unsupported locale returns null`() {
        for (lang in listOf("ar", "ru", "pt")) {
            selector = buildSelector(locale(lang))
            assertNull("Locale $lang should surface unsupported", selector.select())
        }
    }

    @Test
    fun `product matrix selects only product backends`() {
        for (lang in listOf("en", "zh", "de", "ar", "ru")) {
            selector = buildSelector(locale(lang))
            val backend = selector.select()
            if (backend != null) {
                assertTrue(
                    "Locale $lang selected a non-product backend",
                    backend is SenseVoiceBackend || backend is CanaryFlashBackend,
                )
            }
        }
    }

    @Test
    fun `manual override to canary-flash selects canaryFlashBackend`() {
        selector.manualOverride = "canary-flash"
        assertSame(canaryFlashBackend, selector.select())
    }

    @Test
    fun `manual override to sensevoice selects senseVoiceBackend`() {
        selector.manualOverride = "sensevoice"
        assertSame(senseVoiceBackend, selector.select())
    }

    @Test
    fun `manual override to an unknown backend is rejected`() {
        selector.manualOverride = "whisper-cpp"
        assertThrows("Unknown backend override", IllegalStateException::class.java) {
            selector.select()
        }
    }

    @Test
    fun `manual override to unknown backend throws error`() {
        selector.manualOverride = "unknown"
        assertThrows("Unknown backend override", IllegalStateException::class.java) {
            selector.select()
        }
    }
}
