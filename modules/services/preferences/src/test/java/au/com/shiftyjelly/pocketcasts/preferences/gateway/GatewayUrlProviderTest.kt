package au.com.shiftyjelly.pocketcasts.preferences.gateway

import android.content.Context
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@Config(manifest = Config.NONE)
@RunWith(RobolectricTestRunner::class)
class GatewayUrlProviderTest {

    private lateinit var prefs: android.content.SharedPreferences

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().clear().apply()
    }

    private fun provider(buildDefault: String = "") = GatewayUrlResolver(
        prefs = prefs,
        buildDefaultGatewayUrl = buildDefault,
    )

    @Test
    fun `defaults to direct upstream BuildConfig URLs when gateway URL empty`() {
        val gateway = provider(buildDefault = "")

        assertFalse(gateway.isCutoverActive())
        assertEquals(Settings.SERVER_API_URL, gateway.serverApiUrl())
        assertEquals(Settings.SERVER_MAIN_URL, gateway.serverMainUrl())
        assertEquals(Settings.SERVER_CACHE_URL, gateway.serverCacheUrl())
    }

    @Test
    fun `a configured gateway leaves every Pocket Casts host direct`() {
        val gateway = provider(buildDefault = "https://gateway.staging.example.com")

        // isCutoverActive still describes whether a gateway is CONFIGURED, because CloudConfig
        // needs it for Auris /api/v1. It no longer means any Pocket Casts host is remapped.
        assertTrue(gateway.isCutoverActive())
        assertEquals(Settings.SERVER_API_URL, gateway.serverApiUrl())
        assertEquals(Settings.SERVER_MAIN_URL, gateway.serverMainUrl())
        assertEquals(Settings.SERVER_STATIC_URL, gateway.serverStaticUrl())
        assertEquals(Settings.SEARCH_API_URL, gateway.searchApiUrl())
        assertEquals(Settings.SERVER_CACHE_URL, gateway.serverCacheUrl())
    }

    @Test
    fun `SharedPreferences override wins over build default`() {
        val gateway = provider(buildDefault = "https://gateway.staging.example.com")
        prefs.edit().putString(KEY_BASE_URL, "https://override.example.com").apply()

        assertEquals("https://override.example.com", gateway.configuredGatewayUrl())
        // The override still points Auris calls somewhere; it must not move the sync base.
        assertEquals(Settings.SERVER_API_URL, gateway.serverApiUrl())
        assertEquals(Settings.SERVER_MAIN_URL, gateway.serverMainUrl())
    }

    @Test
    fun `explicit empty SharedPreferences override disables cutover`() {
        val gateway = provider(buildDefault = "https://gateway.staging.example.com")
        prefs.edit().putString(KEY_BASE_URL, "").apply()

        assertFalse(gateway.isCutoverActive())
        assertEquals(Settings.SERVER_API_URL, gateway.serverApiUrl())
    }

    @Test
    fun `kill switch still reports itself, and changes nothing about the sync base`() {
        val gateway = provider(buildDefault = "https://gateway.staging.example.com")
        prefs.edit()
            .putBoolean(KEY_DIRECT_UPSTREAM, true)
            .apply()

        assertFalse(gateway.isCutoverActive())
        assertTrue(gateway.isDirectUpstreamForced())
        assertEquals(Settings.SERVER_API_URL, gateway.serverApiUrl())
        assertEquals(Settings.SERVER_MAIN_URL, gateway.serverMainUrl())
    }

    @Test
    fun `kill switch with empty gateway URL stays on direct upstream`() {
        val gateway = provider(buildDefault = "")
        prefs.edit()
            .putBoolean(KEY_DIRECT_UPSTREAM, true)
            .apply()

        assertFalse(gateway.isCutoverActive())
        assertEquals(Settings.SERVER_CACHE_URL, gateway.serverCacheUrl())
    }

    // THE POCKET CASTS API IS NEVER REWRITTEN TO THE GATEWAY.
    //
    // The gateway used to relay unknown routes to one upstream (api.pocketcasts.com), so pointing
    // the sync base at it was harmless. That relay was removed: the gateway now strips credentials
    // and answers unknown routes itself, which on staging turned every sync call into a local 404
    // while the app looked signed in. A staging build is the case that proves it -- its gateway URL
    // is a real, non-empty default, so nothing but the code stands between it and a dead sync.
    @Test
    fun `a staging build's sync base stays on the Pocket Casts API, not the gateway`() {
        val gateway = provider(buildDefault = "https://api-staging.auris.fm")

        assertEquals(
            "sync calls must go straight to Pocket Casts: the gateway no longer relays them",
            Settings.SERVER_API_URL,
            gateway.serverApiUrl(),
        )
    }

    @Test
    fun `no gateway setting moves the sync base off the Pocket Casts API`() {
        val gateway = provider(buildDefault = "https://api-staging.auris.fm")
        prefs.edit().putString(KEY_BASE_URL, "https://gateway.example.com").apply()

        assertEquals(Settings.SERVER_API_URL, gateway.serverApiUrl())
    }

    @Test
    fun `a runtime pref write cannot move the sync base onto the gateway`() {
        val gateway = provider(buildDefault = "")
        prefs.edit().putString(KEY_BASE_URL, "https://gateway.example.com").apply()

        assertEquals(Settings.SERVER_API_URL, gateway.serverApiUrl())
    }
}
