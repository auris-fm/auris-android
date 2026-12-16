package au.com.shiftyjelly.pocketcasts.preferences.gateway

import android.content.Context
import android.content.SharedPreferences
import au.com.shiftyjelly.pocketcasts.preferences.BuildConfig
import au.com.shiftyjelly.pocketcasts.preferences.Settings
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SharedPreferencesGatewayUrlProvider @Inject constructor(
    @ApplicationContext context: Context,
) : GatewayUrlProvider by GatewayUrlResolver(
    prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
    buildDefaultGatewayUrl = BuildConfig.AURIS_GATEWAY_URL,
)

/**
 * Shared resolution logic; construct directly in unit tests with an in-memory
 * [SharedPreferences] and explicit build default.
 *
 * NO POCKET CASTS HOST IS ROUTED THROUGH THE GATEWAY. The gateway used to relay
 * unknown routes to a single upstream (api.pocketcasts.com), which is why [serverApiUrl]
 * was remapped while the cutover was active. It no longer relays: it strips client
 * credentials and answers unknown routes itself, so a remapped sync call gets a local
 * 404 instead of reaching Pocket Casts. The symptom is quiet -- a signed-in app that
 * never syncs -- and a staging build hits it on every sync, because its gateway URL has
 * a real default. Every accessor below therefore returns its upstream URL.
 *
 * Auris-owned `/api/v1/...` routes still use [configuredGatewayUrl] via CloudConfig.
 */
internal class GatewayUrlResolver(
    private val prefs: SharedPreferences,
    private val buildDefaultGatewayUrl: String,
) : GatewayUrlProvider {

    override fun configuredGatewayUrl(): String {
        if (prefs.contains(KEY_BASE_URL)) {
            return prefs.getString(KEY_BASE_URL, null).orEmpty()
        }
        return buildDefaultGatewayUrl
    }

    override fun isDirectUpstreamForced(): Boolean = prefs.getBoolean(KEY_DIRECT_UPSTREAM, false)

    override fun isCutoverActive(): Boolean = configuredGatewayUrl().isNotBlank() && !isDirectUpstreamForced()

    override fun serverMainUrl(): String = Settings.SERVER_MAIN_URL

    /**
     * The Pocket Casts API host, never the gateway.
     *
     * This used to be remapped to the gateway while the cutover was active, because the gateway
     * relayed unknown routes to a single upstream. That relay is gone: the gateway now strips
     * client credentials and answers unknown routes itself, so a remapped sync call is a local
     * 404 rather than a relayed request. On a staging build -- where the gateway URL has a real
     * default -- that is a signed-in app that silently never syncs.
     *
     * Auris-owned `/api/v1/...` calls still go through [configuredGatewayUrl] via CloudConfig;
     * only the Pocket Casts host is pinned here.
     */
    override fun serverApiUrl(): String = Settings.SERVER_API_URL

    override fun serverCacheUrl(): String = Settings.SERVER_CACHE_URL

    override fun serverStaticUrl(): String = Settings.SERVER_STATIC_URL

    override fun serverSharingUrl(): String = Settings.SERVER_SHARING_URL

    override fun serverListUrl(): String = Settings.SERVER_LIST_URL

    override fun searchApiUrl(): String = Settings.SEARCH_API_URL

    override fun webFeedsApiUrl(): String = Settings.WEB_FEEDS_API_URL

}

/**
 * Single source of truth for the auris cloud prefs file name and base-url key.
 * CloudConfig/CloudIdentity (repositories module) must reference these — a
 * mismatch silently desyncs the gateway cutover from cloud routing.
 */
object AurisCloudPrefs {
    const val PREFS_NAME = "auris_cloud"
    const val KEY_BASE_URL = "base_url"
    const val KEY_DIRECT_UPSTREAM = "direct_upstream"
}

internal const val PREFS_NAME = AurisCloudPrefs.PREFS_NAME
internal const val KEY_BASE_URL = AurisCloudPrefs.KEY_BASE_URL
internal const val KEY_DIRECT_UPSTREAM = AurisCloudPrefs.KEY_DIRECT_UPSTREAM
